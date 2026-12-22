package com.mannschaft.app.cms.service;

import com.mannschaft.app.auth.service.UserRowLockService;
import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PublicationRequestStatus;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.dto.PublicationRequestResponse;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.entity.BlogPostPublicationRequestEntity;
import com.mannschaft.app.cms.event.BlogPublicationApprovedEvent;
import com.mannschaft.app.cms.event.BlogPublicationAutoPublishedEvent;
import com.mannschaft.app.cms.event.BlogPublicationRejectedEvent;
import com.mannschaft.app.cms.event.BlogPublicationRequestedEvent;
import com.mannschaft.app.cms.repository.BlogPostPublicationRequestMediaRepository;
import com.mannschaft.app.cms.repository.BlogPostPublicationRequestRepository;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.cms.repository.PublicationRequestHeader;
import com.mannschaft.app.cms.service.PublicationRequestTransitions.Action;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 掲載申請の取引（CMP-261207-0834。申請・取消・承認・却下・取り下げの書き込み）。
 *
 * <p>本クラスの取引は cms の Repository と {@link BlogScopeSettingsService} だけを触る（例外: 申請の取引だけが、退会との
 * 直列化のため申請者の利用者行を {@link UserRowLockService} でロックする。{@link #apply} の注記）。掲載先の門・審査の門・申請者の
 * 所属確認・実名スナップショットなど他ドメインを引く判定は、取引の外（{@link BlogPublicationRequestService}）で済ませて
 * 結果を引数で受け取る（番人 D-3T、CLAUDE.md DB 設計の原則 #5）。</p>
 *
 * <p><b>ロックの取得順</b>は「（申請だけ: 申請者の利用者行 →）掲載元の個人記事行（{@link BlogPostRepository#findForPublicationUpdate}）→ 申請行
 * （{@link BlogPostPublicationRequestRepository#findByIdForUpdate}）→ 写し行 → 容量の契約行」に固定する
 * （申請・承認・即掲載・取り下げ・連動のすべてで同じ。掲載元の削除・退会の連動と直列化し、デッドロックを避ける）。
 * 申請行は見出し（{@link PublicationRequestHeader}）だけを先に読み、エンティティはロック付きで初めて読み込む
 * （同じ永続化コンテキストに古い状態を残さず、待機後の最新の version・状態で照合するため）。</p>
 *
 * <p>審査の判定順は「認可 → version → 状態」。認可は取引の外で済ませ、ここでは version（409 {@code CMS_009}）→
 * 状態（{@link PublicationRequestTransitions}。409 {@code CMS_008}）→ 申請者の所属（409 {@code CMS_034}）の順に照合する。</p>
 *
 * <p>通知はここでは作らず、イベントだけを発行する（commit 後に {@code BlogPublicationNotificationListener} が配送）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BlogPublicationRequestTxService {

    private static final String PENDING_UNIQUE_KEY = "uq_bppr_pending";

    private final BlogPostRepository postRepository;
    private final BlogPostPublicationRequestRepository requestRepository;
    private final BlogPostPublicationRequestMediaRepository requestMediaRepository;
    private final BlogScopeSettingsService scopeSettingsService;
    private final BlogPublicationMediaService mediaService;
    private final ApplicationEventPublisher eventPublisher;
    private final UserRowLockService userRowLockService;

    /** 業務ローカル時刻の壁時計（{@code ClockConfig#wallClock}）。published_at と同一の時間基準。 */
    @Qualifier("wallClock")
    private final Clock wallClock;


    // ═════════════════════════════════════════════════════════════════════
    // 申請
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 掲載を申請する。承認不要 ON の掲載先なら同じ取引で承認し、写しを作る（または差し替える）。
     *
     * <p>掲載先の門と記事の門（存在・個人記事・閲覧可否・作者本人）は呼び出し側が取引の外で済ませている。ここでは
     * 掲載元の記事行をロックしてから、記事の生存と作者本人（並行の削除・改ざんへの備え。404 {@code CMS_001}）→
     * ソーシャル名義（403 {@code CMS_012}）→ 有料（409 {@code CMS_031}）→ 審査待ちの重複（409 {@code CMS_032}）の順に
     * 判定する（F06.1:1586-1597 の判定順 5〜8）。</p>
     *
     * @param postId                 掲載元の個人記事
     * @param userId                 申請者
     * @param teamId                 掲載先チーム（組織なら NULL）
     * @param organizationId         掲載先組織（チームなら NULL）
     * @param requestedVisibility    希望する閲覧範囲
     * @param authorRealNameSnapshot 即掲載の写しに入れる申請者の本名（掲載先の名義の設定で決めた値。不要なら NULL）
     * @return 申請の応答（即掲載なら写しの記事 ID つき）
     */
    @Transactional
    @RetryOnAutoSlugConflict
    public PublicationRequestResponse apply(Long postId, Long userId, Long teamId, Long organizationId, Visibility requestedVisibility,
                         String authorRealNameSnapshot) {
        // 【@Transactional の越境（理由の明記。CLAUDE.md DB 設計の原則 5）】申請者の利用者行（auth）を最初にロックし、
        // 退会を申請していないことをロックの後で確かめる。退会申請（UserService#requestWithdrawal）は同じ利用者行を
        // ロックしてから掲載元の記事行をロックし、作者の申請を取り消す（BlogPublicationWithdrawalEventListener）。
        // 取引の外の確認の後に退会がコミットされても、ここで弾いて退会後の PENDING・写しを作らない。退会が後なら、
        // 退会の連動がこの申請を取り消す（ロック順「利用者行 → 掲載元の記事行」は退会と同じ。検分 P1、AC-58e・76④）。
        // 監査済みの越境として D-3T の AUDITED_CROSS_DOMAIN_TRANSACTIONS に UserRepository だけを載せる
        if (userRowLockService.lock(userId) != UserRowLockService.UserState.ACTIVE) {
            throw new BusinessException(CmsErrorCode.POST_NOT_FOUND);
        }
        BlogPostEntity source = postRepository.findForPublicationUpdate(postId)
                .filter(post -> isPersonalPostOf(post, userId))
                .orElseThrow(() -> new BusinessException(CmsErrorCode.POST_NOT_FOUND));
        if (source.getSocialProfileId() != null) {
            throw new BusinessException(CmsErrorCode.SOCIAL_PROFILE_SHARE_NOT_ALLOWED);
        }
        if (source.getVisibility() == Visibility.CUSTOM) {
            throw new BusinessException(CmsErrorCode.PUBLICATION_PAID_POST_NOT_ALLOWED);
        }
        boolean team = teamId != null;
        boolean pending = team
                ? requestRepository.existsBySourcePostIdAndTeamIdAndStatus(postId, teamId,
                        PublicationRequestStatus.PENDING)
                : requestRepository.existsBySourcePostIdAndOrganizationIdAndStatus(postId, organizationId,
                        PublicationRequestStatus.PENDING);
        if (pending) {
            throw new BusinessException(CmsErrorCode.PUBLICATION_REQUEST_ALREADY_PENDING);
        }

        boolean autoApprove = scopeSettingsService.isPublicationAutoApprove(team, team ? teamId : organizationId);
        Instant now = Instant.now(wallClock);
        BlogPostPublicationRequestEntity.BlogPostPublicationRequestEntityBuilder<?, ?> builder =
                BlogPostPublicationRequestEntity.builder()
                        .sourcePostId(source.getId())
                        .teamId(teamId)
                        .organizationId(organizationId)
                        .applicantId(userId)
                        .snapshotTitle(source.getTitle())
                        .snapshotBody(source.getBody())
                        .snapshotExcerpt(source.getExcerpt())
                        .snapshotCoverImageUrl(source.getCoverImageUrl())
                        .sourcePostVersion(source.getVersion())
                        .requestedVisibility(requestedVisibility);
        if (autoApprove) {
            // 自動承認: reviewer_id は NULL のまま、審査時刻は申請時刻（F06.1 DDL の reviewer_id の説明）
            builder.status(PublicationRequestStatus.APPROVED)
                    .autoApproved(true)
                    .reviewedAt(now)
                    .approvedVisibility(requestedVisibility);
        }
        BlogPostPublicationRequestEntity request = saveRequest(builder.build());
        // 申請中の画像の固定（スナップショットが参照する適格な個人画像。AC-48a）
        List<String> pinned = mediaService.pin(request.getId(), source.getId(), userId, request.getSnapshotBody(),
                request.getSnapshotCoverImageUrl());

        if (!autoApprove) {
            eventPublisher.publishEvent(new BlogPublicationRequestedEvent(request.getId(), userId, teamId,
                    organizationId, request.getSnapshotTitle()));
            log.info("掲載申請: requestId={}, postId={}, teamId={}, organizationId={}",
                    request.getId(), postId, teamId, organizationId);
            return toResponse(request, null, userId);
        }
        BlogPostEntity copy = publishCopy(request, source, requestedVisibility, null, authorRealNameSnapshot, pinned);
        // 複製が済んだので固定を解く（AC-53）
        mediaService.unpin(request.getId());
        eventPublisher.publishEvent(new BlogPublicationAutoPublishedEvent(request.getId(), copy.getId(), userId,
                teamId, organizationId, request.getSnapshotTitle()));
        log.info("掲載申請（承認不要で即掲載）: requestId={}, postId={}, copyPostId={}", request.getId(), postId,
                copy.getId());
        return toResponse(request, copy.getId(), userId);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 取消
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 申請者が自分の審査待ちの申請を取り消す（PENDING → CANCELLED）。掲載先を脱退した後でも取り消せる。
     * 他人の申請・不存在は同一の 404 {@code CMS_033}、PENDING 以外は 409 {@code CMS_008}。申請の固定画像の行は消す。
     *
     * @param requestId 申請 ID
     * @param userId    操作ユーザー
     */
    @Transactional
    public void cancel(UUID requestId, Long userId) {
        PublicationRequestHeader header = requestRepository.findHeaderById(requestId)
                .filter(h -> h.applicantId() != null && h.applicantId().equals(userId))
                .orElseThrow(() -> new BusinessException(CmsErrorCode.PUBLICATION_REQUEST_NOT_FOUND));
        postRepository.findForPublicationUpdate(header.sourcePostId());
        BlogPostPublicationRequestEntity request = lockRequest(requestId);
        PublicationRequestTransitions.next(request.getStatus(), Action.CANCEL);
        request.cancel();
        requestRepository.saveAndFlush(request);
        requestMediaRepository.deleteByPublicationRequestIdIn(List.of(requestId));
        log.info("掲載申請の取消: requestId={}, userId={}", requestId, userId);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 承認・却下
    // ═════════════════════════════════════════════════════════════════════

    /**
     * スコープ管理者が申請を承認し、写しを作る（既に写しがあれば同じ行の中身を差し替える）。
     *
     * <p>認可は呼び出し側が取引の外で済ませている。ここでは version → 状態 → 申請者の所属 → 予約の可否の順に照合する。
     * 既存の写し（掲載中・予約中）がある申請の承認で予約日時を指定すると 400 {@code COMMON_001}（裁定 Q2=(b)）。</p>
     *
     * @param header                 申請の見出し（取引の外で読んだもの）
     * @param reviewerId             承認する者
     * @param version                要求の version
     * @param visibility             写しの閲覧範囲
     * @param scheduledAt            掲載の予約日時（NULL = 承認と同時に掲載）。現在より後であることは呼び出し側で検証済み
     * @param applicantIsMember      申請者がいま掲載先の正式メンバー以上か（取引の外で判定した値）
     * @param authorRealNameSnapshot 写しに入れる申請者の本名（承認時点の掲載先の名義の設定で決めた値）
     * @return 承認した申請の応答（写しの記事 ID つき）
     */
    @Transactional
    @RetryOnAutoSlugConflict
    public PublicationRequestResponse approve(PublicationRequestHeader header, Long reviewerId, Integer version, Visibility visibility,
                           Instant scheduledAt, boolean applicantIsMember, String authorRealNameSnapshot) {
        BlogPostEntity source = postRepository.findForPublicationUpdate(header.sourcePostId()).orElse(null);
        BlogPostPublicationRequestEntity request = lockRequest(header.id());
        assertVersion(request, version);
        PublicationRequestTransitions.next(request.getStatus(), Action.APPROVE);
        if (source == null) {
            // 掲載元が削除済み（連動で取り消されるはずの申請）。写しを作らない
            throw new BusinessException(CmsErrorCode.INVALID_STATUS_TRANSITION);
        }
        if (!applicantIsMember) {
            throw new BusinessException(CmsErrorCode.PUBLICATION_APPLICANT_NOT_SCOPE_MEMBER);
        }
        BlogPostEntity copy = publishCopy(request, source, visibility, scheduledAt, authorRealNameSnapshot,
                mediaService.pinnedKeys(request.getId()));
        request.approve(reviewerId, Instant.now(wallClock), visibility, scheduledAt);
        requestRepository.saveAndFlush(request);
        // 複製が済んだので固定を解く（AC-53。ほかの申請の固定は残す＝AC-85）
        mediaService.unpin(request.getId());
        // 写しの実際の状態で通知を出し分ける（予約中なら「掲載されました」と断定しない。検分 P2）
        Instant scheduledPublishAt = copy.getStatus() == PostStatus.PUBLISHED || copy.getPublishedAt() == null ? null
                : copy.getPublishedAt().atZone(wallClock.getZone()).toInstant();
        eventPublisher.publishEvent(new BlogPublicationApprovedEvent(request.getId(), copy.getId(),
                request.getApplicantId(), reviewerId, request.getTeamId(), request.getOrganizationId(),
                request.getSnapshotTitle(), scheduledPublishAt));
        log.info("掲載申請の承認: requestId={}, reviewerId={}, copyPostId={}", request.getId(), reviewerId,
                copy.getId());
        return toResponse(request, copy.getId(), reviewerId);
    }

    /**
     * スコープ管理者が申請を却下する（PENDING → REJECTED）。写しは作らず、申請の固定画像の行を消す。
     * 申請者が掲載先を脱退していても却下できる。
     *
     * @param header     申請の見出し（取引の外で読んだもの）
     * @param reviewerId 却下する者
     * @param version    要求の version
     * @param reason     却下理由
     * @return 却下した申請の応答
     */
    @Transactional
    public PublicationRequestResponse reject(PublicationRequestHeader header, Long reviewerId, Integer version,
                                                   String reason) {
        postRepository.findForPublicationUpdate(header.sourcePostId());
        BlogPostPublicationRequestEntity request = lockRequest(header.id());
        assertVersion(request, version);
        PublicationRequestTransitions.next(request.getStatus(), Action.REJECT);
        request.reject(reviewerId, Instant.now(wallClock), reason);
        requestRepository.saveAndFlush(request);
        requestMediaRepository.deleteByPublicationRequestIdIn(List.of(request.getId()));
        eventPublisher.publishEvent(new BlogPublicationRejectedEvent(request.getId(), request.getApplicantId(),
                reviewerId, request.getTeamId(), request.getOrganizationId(), request.getSnapshotTitle(), reason));
        log.info("掲載申請の却下: requestId={}, reviewerId={}", request.getId(), reviewerId);
        return toResponse(request, null, reviewerId);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 取り下げ
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 掲載を取り下げる（写しを論理削除し、写しが指す申請を APPROVED → WITHDRAWN にする）。
     *
     * <p>書込の判定（スコープ管理者または作者）は呼び出し側が取引の外で済ませている。写しから外れた旧版の APPROVED の
     * 申請行は変えない。取り下げ済み・不存在の写しは 404 {@code CMS_001}。</p>
     *
     * @param copyPostId           写しの記事 ID
     * @param sourcePostId         取引の外で読んだ写しの掲載元（ロック順を決めるため）
     * @param publicationRequestId 取引の外で読んだ写しの申請
     * @param actor                取り下げる者
     */
    @Transactional
    public void withdraw(Long copyPostId, Long sourcePostId, UUID publicationRequestId, Long actor) {
        postRepository.findForPublicationUpdate(sourcePostId);
        BlogPostPublicationRequestEntity request = lockRequest(publicationRequestId);
        BlogPostEntity locked = postRepository.findForPublicationUpdate(copyPostId)
                .filter(BlogPostEntity::isPublicationCopy)
                .orElseThrow(() -> new BusinessException(CmsErrorCode.POST_NOT_FOUND));
        if (!Objects.equals(locked.getPublicationRequestId(), request.getId())) {
            // 読んだ後に再申請の承認で中身が差し替わった。取り下げの対象（写しが指す申請）が変わったので取り直させる
            throw new BusinessException(CmsErrorCode.VERSION_CONFLICT);
        }
        PublicationRequestTransitions.next(request.getStatus(), Action.WITHDRAW);
        request.withdraw(actor, Instant.now(wallClock));
        requestRepository.saveAndFlush(request);
        locked.softDelete();
        postRepository.saveAndFlush(locked);
        // 写しの複製画像の紐付けを外し、孤立掃除で回収させる（AC-77。ロールバックすれば紐付けは残る）
        mediaService.unlinkCopies(List.of(locked.getId()));
        log.info("掲載の取り下げ: copyPostId={}, requestId={}, actor={}", locked.getId(), request.getId(), actor);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 内部
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 写しを作る、または掲載先に生存中の写しがあれば同じ行（ID・slug・状態・公開日時）のまま中身を差し替える。
     * 写しの行は掲載元の記事行・申請行の後にロックする。固定中の画像は掲載先へ複製し、写しの本文・カバーを新しいキーに
     * 書き換える（容量の契約行のロックは写し行の後。{@link BlogPublicationMediaService}）。
     */
    private BlogPostEntity publishCopy(BlogPostPublicationRequestEntity request, BlogPostEntity source,
                                       Visibility visibility, Instant scheduledAt, String authorRealNameSnapshot,
                                       List<String> pinnedKeys) {
        boolean team = request.targetsTeam();
        BlogPostEntity existing = (team
                ? postRepository.findLiveTeamCopyForUpdate(source.getId(), request.getTeamId())
                : postRepository.findLiveOrganizationCopyForUpdate(source.getId(), request.getOrganizationId()))
                .orElse(null);
        if (existing != null) {
            if (scheduledAt != null) {
                // 既存の写し（掲載中・予約中）の差し替えは予約できない（裁定 Q2=(b)）
                throw new BusinessException(CommonErrorCode.COMMON_001);
            }
            BlogPublicationMediaService.CopyPlan plan = planCopy(request, pinnedKeys);
            existing.replacePublicationContent(request.getId(), request.getSnapshotTitle(),
                    plan.body(), request.getSnapshotExcerpt(), plan.cover(), visibility);
            BlogPostEntity replaced = postRepository.saveAndFlush(existing);
            // 本名の写しは通常の更新から外した列（退会の匿名化を古いエンティティで書き戻さないため。CMP-261217-1530）。
            // 写しの行ロックの下で明示的に取り直す。申請者は承認の状態遷移（PENDING のみ）で退会していないことが
            // 保証される（退会申請が PENDING を取り消す）ので、退会者の本名をここで再び書くことはない
            postRepository.replaceAuthorRealNameSnapshot(replaced.getId(), authorRealNameSnapshot);
            mediaService.executeCopy(plan, replaced.getId(), true);
            return replaced;
        }
        BlogPublicationMediaService.CopyPlan plan = planCopy(request, pinnedKeys);
        String slug = uniqueSlug(request.getTeamId(), request.getOrganizationId(), source.getSlug());
        BlogPostEntity copy = BlogPostEntity.newPublicationCopy(request.getTeamId(), request.getOrganizationId(),
                request.getApplicantId(), source.getId(), request.getId(), slug, request.getSnapshotTitle(),
                plan.body(), request.getSnapshotExcerpt(), plan.cover(), visibility, authorRealNameSnapshot);
        LocalDateTime baseTime = LocalDateTime.now(wallClock);
        LocalDateTime publishAt = scheduledAt == null ? null
                : LocalDateTime.ofInstant(scheduledAt, wallClock.getZone());
        copy.publish(publishAt, baseTime);
        BlogPostEntity saved;
        try {
            saved = postRepository.saveAndFlush(copy);
        } catch (DataIntegrityViolationException e) {
            if (BlogSlugAutoConflictException.isSlugUniqueViolation(e)) {
                // 同時に作られた記事と slug がぶつかった。取引の外で採番からやり直す（BlogSlugConflictRetryAspect）
                throw new BlogSlugAutoConflictException(e);
            }
            throw e;
        }
        mediaService.executeCopy(plan, saved.getId(), false);
        return saved;
    }

    private BlogPublicationMediaService.CopyPlan planCopy(BlogPostPublicationRequestEntity request,
                                                          List<String> pinnedKeys) {
        return mediaService.planCopy(pinnedKeys, request.getApplicantId(), request.getSnapshotBody(),
                request.getSnapshotCoverImageUrl(), request.getTeamId(), request.getOrganizationId());
    }

    /** 掲載先で生存中の記事と重ならない slug（掲載元の slug を基にし、使用済みなら連番を付ける）。 */
    private String uniqueSlug(Long teamId, Long organizationId, String sourceSlug) {
        String base = sourceSlug == null || sourceSlug.isBlank()
                ? UUID.randomUUID().toString().substring(0, 12)
                : sourceSlug.substring(0, Math.min(sourceSlug.length(), 180));
        if (!slugExists(teamId, organizationId, base)) {
            return base;
        }
        for (int n = 2; n <= 100; n++) {
            String candidate = base + "-" + n;
            if (!slugExists(teamId, organizationId, candidate)) {
                return candidate;
            }
        }
        return base + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private boolean slugExists(Long teamId, Long organizationId, String slug) {
        return teamId != null
                ? postRepository.existsByTeamIdAndSlug(teamId, slug)
                : postRepository.existsByOrganizationIdAndSlug(organizationId, slug);
    }

    private BlogPostPublicationRequestEntity lockRequest(UUID requestId) {
        return requestRepository.findByIdForUpdate(requestId)
                .orElseThrow(() -> new BusinessException(CmsErrorCode.PUBLICATION_REQUEST_NOT_FOUND));
    }

    private static void assertVersion(BlogPostPublicationRequestEntity request, Integer version) {
        if (!Objects.equals(request.getVersion(), version)) {
            throw new BusinessException(CmsErrorCode.VERSION_CONFLICT);
        }
    }

    private BlogPostPublicationRequestEntity saveRequest(BlogPostPublicationRequestEntity request) {
        try {
            return requestRepository.saveAndFlush(request);
        } catch (DataIntegrityViolationException e) {
            if (mentions(e, PENDING_UNIQUE_KEY)) {
                // 掲載元の記事行のロックで直列化しているので通常は起きないが、一意キーを最後の防衛線にする
                throw new BusinessException(CmsErrorCode.PUBLICATION_REQUEST_ALREADY_PENDING, e);
            }
            throw e;
        }
    }

    private static boolean mentions(Throwable failure, String fragment) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (cause.getMessage() != null && cause.getMessage().contains(fragment)) {
                return true;
            }
        }
        return false;
    }

    private static PublicationRequestResponse toResponse(BlogPostPublicationRequestEntity request, Long copyPostId,
                                                         Long viewerId) {
        return PublicationRequestResponse.builder()
                .id(request.getId())
                .sourcePostId(request.getSourcePostId())
                .teamId(request.getTeamId())
                .organizationId(request.getOrganizationId())
                .status(request.getStatus())
                .requestedVisibility(request.getRequestedVisibility())
                .approvedVisibility(request.getApprovedVisibility())
                .scheduledAt(request.getScheduledAt())
                .autoApproved(request.isAutoApproved())
                .reviewedAt(request.getReviewedAt())
                .rejectionReason(request.getRejectionReason())
                .version(request.getVersion())
                .createdAt(request.getCreatedAt())
                .copyPostId(copyPostId)
                .canCancel(request.getStatus() == PublicationRequestStatus.PENDING
                        && Objects.equals(request.getApplicantId(), viewerId))
                .build();
    }

    /** 個人ブログの記事（チーム・組織の記事でも写しでもない）で、作者本人のものか。 */
    static boolean isPersonalPostOf(BlogPostEntity post, Long userId) {
        return isPersonalPost(post) && Objects.equals(post.getUserId(), userId);
    }

    /** 個人ブログの記事（チーム・組織の記事でも写しでもない）か。 */
    static boolean isPersonalPost(BlogPostEntity post) {
        return post.getUserId() != null && post.getTeamId() == null && post.getOrganizationId() == null
                && !post.isPublicationCopy();
    }
}
