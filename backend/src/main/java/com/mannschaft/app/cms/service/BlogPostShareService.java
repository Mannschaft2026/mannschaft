package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.CmsMapper;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.dto.BlogPreviewTokenResponse;
import com.mannschaft.app.cms.dto.SharePostRequest;
import com.mannschaft.app.cms.dto.SharePostResponse;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.entity.BlogPostShareEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.cms.repository.BlogPostShareRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import com.mannschaft.app.common.token.IssuedToken;
import com.mannschaft.app.common.token.SecretTokenVault;

/**
 * ブログ記事の共有・プレビュートークンサービス。
 *
 * <p>外部公開系の操作（チーム/組織への共有、プレビュートークン発行/失効）を担当する。
 * リファクタリング第10弾で {@link BlogPostService} から分離。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class BlogPostShareService {

    /** プレビューリンクの有効時間（時間）。 */
    static final long PREVIEW_TOKEN_TTL_HOURS = 24;
    /** プレビュー閲覧ページ（FE）のパス。末尾にトークンを連結する。 */
    static final String PREVIEW_PAGE_PATH = "/blog/preview/";

    private final BlogPostRepository postRepository;
    private final BlogPostShareRepository shareRepository;
    private final CmsMapper cmsMapper;
    private final AccessControlService accessControlService;
    /** 書込の門で、書込不可のとき閲覧可否を判定する（CMP-261125-2033 存在オラクル対策）。 */
    private final ContentVisibilityChecker contentVisibilityChecker;
    /** 業務ローカル時刻の壁時計（{@code ClockConfig#wallClock}）。published_at と同一の時間基準。 */
    @Qualifier("wallClock")
    private final Clock wallClock;
    /** 秘密トークンの金庫（乱数生成とハッシュ）。平文トークンを自前で作らない。 */
    private final SecretTokenVault secretTokenVault;

    /** プレビューリンクの起点（正準プロパティ app.base-url）。 */
    @Value("${app.base-url}")
    private String appBaseUrl;

    /**
     * 個人ブログ記事をチーム/組織に共有する。
     *
     * <p><b>個人記事専用（CMP-261202-1740）</b>: 本経路（{@code /users/me/blog/posts/{id}/share}）は個人ブログ
     * （{@code user_id} スコープ）の記事だけを受け付ける。チーム・組織の記事（{@code user_id IS NULL}。DB の
     * {@code chk_bp_scope} でスコープ列は排他）は、操作者や記事の状態に関わらず、書込の門より前に不存在と同一の
     * 404 {@link CmsErrorCode#POST_NOT_FOUND} で拒む（スコープ管理者・SYSTEM_ADMIN を書込の門で通さない・存在オラクルにしない）。
     * 判定順: 共有先の門（Controller の {@link BlogShareTargetGuard}）→ 記事の存在と個人スコープ → 書込の門
     * → 予約中 → 非公開 → ソーシャルプロフィール名義 → 重複。</p>
     *
     * <p>認可根治戦役 Wave3-B7: {@link BlogPostViewAccessGuard#assertWritableOrHide} で
     * 投稿者本人のみに制限する（個人記事にスコープ ADMIN は無い）。それ以外は記事を閲覧できるなら 403、
     * 閲覧できないなら不存在と同一の 404 CMS_001（CMP-261125-2033 存在オラクル対策）。</p>
     */
    @Transactional
    public SharePostResponse sharePost(Long postId, Long userId, SharePostRequest request) {
        BlogPostEntity entity = findPostOrThrow(postId);
        // 個人用の共有経路はチーム・組織の記事を受け付けない（CMP-261202-1740）。書込の門より前に、不存在と同一の 404 に畳む。
        if (entity.getUserId() == null) {
            throw new BusinessException(CmsErrorCode.POST_NOT_FOUND);
        }
        BlogPostViewAccessGuard.assertWritableOrHide(contentVisibilityChecker, accessControlService, entity, userId);

        // 予約公開待ちの記事は共有不可（issue #2616・AC-6）。
        // 予約中の記事は「公開時刻まで DRAFT に留め置く」ことで公開系クエリから隔離しているが、
        // 共有は記事を他スコープへ配る別経路であり、ここを塞がないと予約時刻より前に露出する
        // （予約の意味が失われる）。共有したい場合は公開時刻の到来を待つか、予約を解除する。
        //
        // 素の下書き（published_at IS NULL の DRAFT）は従来どおり共有できる。こちらは
        // 「公開前の記事を共有先スコープに見せて意見をもらう」既存の運用であり、
        // 認可契約テスト CmsBlogPostWriteScopeContractIT が 201 を固定している既定の振る舞い。
        if (isScheduled(entity)) {
            throw new BusinessException(CmsErrorCode.SCHEDULED_POST_SHARE_NOT_ALLOWED);
        }

        // 非公開（UNPUBLISHED）の記事は共有不可（CMP-261202-1047）。公開面から下げた記事を他スコープへ配らない。
        if (entity.getStatus() == PostStatus.UNPUBLISHED) {
            throw new BusinessException(CmsErrorCode.INVALID_STATUS_TRANSITION);
        }

        // ソーシャルプロフィール名義の記事は共有不可
        if (entity.getSocialProfileId() != null) {
            throw new BusinessException(CmsErrorCode.SOCIAL_PROFILE_SHARE_NOT_ALLOWED);
        }

        // 重複チェック
        if (request.getTeamId() != null) {
            shareRepository.findByBlogPostIdAndTeamId(postId, request.getTeamId())
                    .ifPresent(s -> { throw new BusinessException(CmsErrorCode.DUPLICATE_SHARE); });
        } else if (request.getOrganizationId() != null) {
            shareRepository.findByBlogPostIdAndOrganizationId(postId, request.getOrganizationId())
                    .ifPresent(s -> { throw new BusinessException(CmsErrorCode.DUPLICATE_SHARE); });
        }

        BlogPostShareEntity share = BlogPostShareEntity.builder()
                .blogPostId(postId)
                .teamId(request.getTeamId())
                .organizationId(request.getOrganizationId())
                .sharedBy(userId)
                .build();
        BlogPostShareEntity saved = shareRepository.save(share);

        log.info("記事共有: postId={}, shareId={}", postId, saved.getId());
        return new SharePostResponse(saved.getId(), postId, saved.getTeamId(), saved.getOrganizationId());
    }

    /**
     * 共有を取り消す。
     *
     * <p>認可根治戦役 Wave3-B7: 記事所有者/スコープADMIN以外は403（閲覧できない記事は不存在と同一の
     * 404 CMS_001。CMP-261125-2033。記事の門が先に走るため shareId の存否に関わらない）に加え、
     * {@code shareId} が {@code postId} 配下の共有でない越境アクセス（BOLA、既存是正済）は
     * 存在秘匿のため不在と同一の {@link CmsErrorCode#SHARE_NOT_FOUND}（404）を返す。</p>
     */
    @Transactional
    public void revokeShare(Long postId, Long shareId, Long userId) {
        BlogPostEntity entity = findPostOrThrow(postId);
        BlogPostViewAccessGuard.assertWritableOrHide(contentVisibilityChecker, accessControlService, entity, userId);

        BlogPostShareEntity share = shareRepository.findById(shareId)
                .orElseThrow(() -> new BusinessException(CmsErrorCode.SHARE_NOT_FOUND));

        if (!share.getBlogPostId().equals(postId)) {
            throw new BusinessException(CmsErrorCode.SHARE_NOT_FOUND);
        }

        shareRepository.delete(share);
        log.info("共有取消: postId={}, shareId={}", postId, shareId);
    }

    /**
     * プレビュートークンを発行する。
     *
     * <p>認可根治戦役 Wave3-B7: {@link BlogPostViewAccessGuard#assertWritableOrHide} で
     * 投稿者本人（または記事のスコープADMIN）のみに制限する。それ以外は記事を閲覧できるなら 403、
     * 閲覧できないなら不存在と同一の 404 CMS_001（CMP-261125-2033 存在オラクル対策）。</p>
     */
    @Transactional
    public BlogPreviewTokenResponse issuePreviewToken(Long id, Long userId) {
        BlogPostEntity entity = findPostOrThrow(id);
        BlogPostViewAccessGuard.assertWritableOrHide(contentVisibilityChecker, accessControlService, entity, userId);
        // 認可（上）の後に状態を判定する。閲覧側（BlogPreviewQueryService）が通すのは DRAFT / PENDING_REVIEW だけなので、
        // それ以外へ発行すると必ず 404 になるリンクができる。発行の時点で 409 にする。
        if (entity.getStatus() == PostStatus.PUBLISHED) {
            throw new BusinessException(CmsErrorCode.ALREADY_PUBLISHED);
        }
        if (entity.getStatus() != PostStatus.DRAFT && entity.getStatus() != PostStatus.PENDING_REVIEW) {
            throw new BusinessException(CmsErrorCode.PREVIEW_STATUS_NOT_ALLOWED);
        }

        // 平文は金庫で発行し、保存するのはハッシュだけ。平文は応答の1回だけ返す（ログにも出さない）。
        // 再発行はハッシュの上書きなので、旧トークンは同じ保存で失効する（1記事に1本）。
        IssuedToken issued = secretTokenVault.issueBase64Url();
        LocalDateTime expiresAt = LocalDateTime.now(wallClock).plusHours(PREVIEW_TOKEN_TTL_HOURS);
        entity.issuePreviewToken(issued.hash(), expiresAt);
        postRepository.save(entity);
        log.info("プレビュートークン発行: postId={}", id);
        return new BlogPreviewTokenResponse(
                id,
                issued.plaintext(),
                appBaseUrl + PREVIEW_PAGE_PATH + issued.plaintext(),
                expiresAt.atZone(wallClock.getZone()).toOffsetDateTime());
    }

    /**
     * プレビュートークンを無効化する。
     */
    @Transactional
    public void revokePreviewToken(Long id, Long userId) {
        BlogPostEntity entity = findPostOrThrow(id);
        BlogPostViewAccessGuard.assertWritableOrHide(contentVisibilityChecker, accessControlService, entity, userId);
        entity.clearPreviewToken();
        postRepository.save(entity);
        log.info("プレビュートークン無効化: postId={}", id);
    }

    /**
     * 記事が「予約公開待ち」かを判定する（issue #2616）。
     *
     * <p>予約中は {@code status = DRAFT} のまま {@code published_at} に未来時刻を持つ
     * （{@code PostStatus.SCHEDULED} は新設しない。{@code BlogPostEntity#publish} 参照）。</p>
     *
     * <p><b>時間基準:</b> {@code published_at} は JVM 既定ゾーン基準の壁時計として書かれるため、
     * 判定にも {@code ClockConfig#wallClock}（同一プロパティ由来の壁時計）を使う。UTC 固定の
     * {@code utcClock} を使うと JST 環境で 9 時間ずれ、予約中の記事を「公開済み扱い」に誤判定して
     * 共有をすり抜けさせてしまう。</p>
     */
    private boolean isScheduled(BlogPostEntity entity) {
        return entity.getStatus() == PostStatus.DRAFT
                && entity.getPublishedAt() != null
                && entity.getPublishedAt().isAfter(LocalDateTime.now(wallClock));
    }

    /**
     * 記事エンティティを取得する。存在しない場合は例外をスローする。
     */
    private BlogPostEntity findPostOrThrow(Long id) {
        return postRepository.findById(id)
                .orElseThrow(() -> new BusinessException(CmsErrorCode.POST_NOT_FOUND));
    }
}
