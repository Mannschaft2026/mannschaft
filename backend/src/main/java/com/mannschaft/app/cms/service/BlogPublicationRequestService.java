package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.dto.PublicationRequestApplyRequest;
import com.mannschaft.app.cms.dto.PublicationRequestApproveRequest;
import com.mannschaft.app.cms.dto.PublicationRequestRejectRequest;
import com.mannschaft.app.cms.dto.PublicationRequestResponse;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.repository.BlogPostPublicationRequestRepository;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.cms.repository.PublicationRequestHeader;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.publicview.service.PostAuthorSnapshotService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;

/**
 * 個人ブログ記事の掲載申請の入口（CMP-261207-0834。仕様 F06.1「掲載申請フロー」）。
 *
 * <p><b>取引を持たない</b>: 掲載先の門（team / organization / role）・審査の門・申請者の所属・実名スナップショット
 * （publicview）・閲覧可否（F00）は他ドメインの Service を引くため、ここで取引の外から順に呼び、cms の Repository
 * だけを触る書き込みは {@link BlogPublicationRequestTxService} の取引に渡す（番人 D-3T、CLAUDE.md DB 設計の原則 #5）。</p>
 *
 * <p>判定順は仕様どおり。申請: 入力 400 → 掲載先 404 {@code CMS_024}/{@code CMS_025} → 記事 404 {@code CMS_001}／
 * 403 {@code COMMON_002} → 取引の中でソーシャル 403 {@code CMS_012} → 有料 409 {@code CMS_031} → 重複 409 {@code CMS_032}。
 * 審査: 認可（404 {@code CMS_033}／403 {@code COMMON_002}）→ 取引の中で version → 状態 → 申請者の所属。</p>
 */
@Service
@RequiredArgsConstructor
public class BlogPublicationRequestService {

    private final BlogPostRepository postRepository;
    private final BlogPostPublicationRequestRepository requestRepository;
    private final BlogPublicationTargetGuard targetGuard;
    private final BlogPublicationReviewAccessGuard reviewAccessGuard;
    private final BlogPublicationRequestTxService txService;
    private final PostAuthorSnapshotService postAuthorSnapshotService;
    private final ContentVisibilityChecker contentVisibilityChecker;
    private final AccessControlService accessControlService;

    /** 業務ローカル時刻の壁時計（{@code ClockConfig#wallClock}）。予約日時の過去判定に使う。 */
    @Qualifier("wallClock")
    private final Clock wallClock;

    /**
     * 掲載を申請する（承認不要 ON の掲載先なら即掲載）。
     *
     * @param postId  掲載元の個人記事
     * @param userId  申請者
     * @param request 掲載先と希望の閲覧範囲（Bean Validation 済み）
     * @return 申請の応答（即掲載なら写しの記事 ID つき）
     */
    public PublicationRequestResponse apply(Long postId, Long userId, PublicationRequestApplyRequest request) {
        Long teamId = request.getTeamId();
        Long organizationId = request.getOrganizationId();
        targetGuard.assertPublishable(userId, teamId, organizationId);
        assertOwnPersonalPost(postId, userId);
        String snapshot = realNameSnapshot(teamId, organizationId, userId);
        return txService.apply(postId, userId, teamId, organizationId, request.getRequestedVisibility(), snapshot);
    }

    /**
     * 申請者が自分の審査待ちの申請を取り消す。
     *
     * @param requestId 申請 ID（文字列。UUID でなければ不存在と同じ 404 {@code CMS_033}）
     * @param userId    操作ユーザー
     */
    public void cancel(String requestId, Long userId) {
        txService.cancel(parseRequestId(requestId), userId);
    }

    /**
     * スコープ管理者が申請を承認する。
     *
     * @param requestId 申請 ID（文字列）
     * @param userId    操作ユーザー
     * @param request   version・閲覧範囲・予約日時（Bean Validation 済み）
     * @return 承認後の申請（写しの記事 ID つき）
     */
    public PublicationRequestResponse approve(String requestId, Long userId, PublicationRequestApproveRequest request) {
        PublicationRequestHeader header = reviewableHeader(requestId, userId);
        Instant scheduledAt = request.getScheduledAt() == null ? null : request.getScheduledAt().toInstant();
        if (scheduledAt != null
                && !scheduledAt.truncatedTo(ChronoUnit.SECONDS)
                .isAfter(Instant.now(wallClock).truncatedTo(ChronoUnit.SECONDS))) {
            // 予約日時は現在より後（秒精度）。同時刻・過去は入力の誤り
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }
        boolean member = targetGuard.isRegularMember(header.applicantId(), header.targetsTeam(), header.scopeId());
        String snapshot = member
                ? realNameSnapshot(header.teamId(), header.organizationId(), header.applicantId())
                : null;
        return txService.approve(header, userId, request.getVersion(), request.getVisibility(), scheduledAt, member,
                snapshot);
    }

    /**
     * スコープ管理者が申請を却下する。
     *
     * @param requestId 申請 ID（文字列）
     * @param userId    操作ユーザー
     * @param request   version・却下理由（Bean Validation 済み）
     * @return 却下後の申請
     */
    public PublicationRequestResponse reject(String requestId, Long userId, PublicationRequestRejectRequest request) {
        PublicationRequestHeader header = reviewableHeader(requestId, userId);
        return txService.reject(header, userId, request.getVersion(), request.getRejectionReason());
    }

    /**
     * 掲載を取り下げる（写しの論理削除）。掲載先のスコープ管理者（ADMIN、MANAGE_CONTENT を持つ DEPUTY_ADMIN）と
     * 写しの作者（掲載先を脱退した後も）が書き込める。書けない者は、写しを閲覧できれば 403 {@code COMMON_002}、
     * できなければ不存在と同じ 404 {@code CMS_001}。写しでない記事・取り下げ済みの写しも 404 {@code CMS_001}。
     *
     * @param copyPostId 写しの記事 ID
     * @param userId     操作ユーザー
     */
    public void withdraw(Long copyPostId, Long userId) {
        BlogPostEntity copy = postRepository.findById(copyPostId)
                .filter(BlogPostEntity::isPublicationCopy)
                .orElseThrow(() -> new BusinessException(CmsErrorCode.POST_NOT_FOUND));
        boolean team = copy.getTeamId() != null;
        boolean writable = BlogPostViewAccessGuard.isScopeManager(accessControlService, userId,
                team ? copy.getTeamId() : copy.getOrganizationId(), team ? "TEAM" : "ORGANIZATION")
                || Objects.equals(userId, copy.getAuthorId());
        BlogPostViewAccessGuard.assertWritableOrHide(contentVisibilityChecker, copy, userId, writable,
                CommonErrorCode.COMMON_002);
        txService.withdraw(copy.getId(), copy.getSourcePostId(), copy.getPublicationRequestId(), userId);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 内部
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 申請できる記事か（存在・個人記事・作者本人）。不存在・チーム／組織の記事・写し・見えない他人の記事は同一の
     * 404 {@code CMS_001}、見える他人の記事は 403 {@code COMMON_002}。取引の中でロックした後にも生存と作者を確かめ直す。
     */
    private void assertOwnPersonalPost(Long postId, Long userId) {
        BlogPostEntity post = postRepository.findById(postId)
                .filter(BlogPublicationRequestTxService::isPersonalPost)
                .orElseThrow(() -> new BusinessException(CmsErrorCode.POST_NOT_FOUND));
        BlogPostViewAccessGuard.assertWritableOrHide(contentVisibilityChecker, post, userId,
                Objects.equals(post.getUserId(), userId), CommonErrorCode.COMMON_002);
    }

    /** 申請の見出しを読み、審査の門（認可）を通す。不正な UUID・不存在は 404 {@code CMS_033}。 */
    private PublicationRequestHeader reviewableHeader(String requestId, Long userId) {
        PublicationRequestHeader header = requestRepository.findHeaderById(parseRequestId(requestId))
                .orElseThrow(() -> new BusinessException(CmsErrorCode.PUBLICATION_REQUEST_NOT_FOUND));
        reviewAccessGuard.requireReviewer(header.targetsTeam(), header.scopeId(), userId);
        return header;
    }

    /** 写しに入れる申請者の本名（掲載先の名義の設定で決まる。裁定 Q6）。 */
    private String realNameSnapshot(Long teamId, Long organizationId, Long applicantId) {
        if (applicantId == null) {
            return null;
        }
        return teamId != null
                ? postAuthorSnapshotService.resolveForTeamPost(teamId, applicantId)
                : postAuthorSnapshotService.resolveForOrganizationPost(organizationId, applicantId);
    }

    private static UUID parseRequestId(String requestId) {
        try {
            return UUID.fromString(requestId);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new BusinessException(CmsErrorCode.PUBLICATION_REQUEST_NOT_FOUND);
        }
    }
}
