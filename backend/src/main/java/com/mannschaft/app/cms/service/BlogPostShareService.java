package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.CmsMapper;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.dto.BlogPreviewTokenResponse;
import com.mannschaft.app.cms.dto.BlogPreviewTokenRevokeResponse;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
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
 * ブログ記事のプレビュートークンサービス。
 *
 * <p>下書きを外部の閲覧者に見せるプレビューリンク（プレビュートークン）の発行・無効化を担当する。
 * リファクタリング第10弾で {@link BlogPostService} から分離。</p>
 *
 * <p>旧来はチーム／組織への「共有」も担っていたが、共有 API とその表は
 * CMP-261216-1649 で撤去した（掲載先への掲載は掲載申請 {@link BlogPublicationRequestService} に移行済み。
 * CMP-261207-0834）。クラス名は D-3T の凍結表との対応を保つため据え置く。</p>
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
        // flush して、加算後の version を返す（編集画面が次の保存へ送る version になる。CMP-261230-1201）
        postRepository.flush();
        log.info("プレビュートークン発行: postId={}", id);
        return new BlogPreviewTokenResponse(
                id,
                issued.plaintext(),
                appBaseUrl + PREVIEW_PAGE_PATH + issued.plaintext(),
                expiresAt.atZone(wallClock.getZone()).toOffsetDateTime(),
                entity.getVersion());
    }

    /**
     * プレビュートークンを無効化する。
     *
     * <p>有効なリンクが無くても version を必ず 1 進める（PUT・リビジョン復元と同じ）。進めないと、間に他者の更新が
     * 1 回入ったときの応答が「読込時 + 1」になり、編集画面が自分の操作の結果と取り違えて他者の更新を上書きする
     * （CMP-261230-1201）。</p>
     */
    @Transactional
    public BlogPreviewTokenRevokeResponse revokePreviewToken(Long id, Long userId) {
        BlogPostEntity entity = findPostOrThrow(id);
        BlogPostViewAccessGuard.assertWritableOrHide(contentVisibilityChecker, accessControlService, entity, userId);
        entity.clearPreviewToken();
        entity.forceVersionIncrement();
        postRepository.save(entity);
        // flush して、加算後の version を返す（編集画面が次の保存へ送る version になる）
        postRepository.flush();
        log.info("プレビュートークン無効化: postId={}", id);
        return new BlogPreviewTokenRevokeResponse(id, entity.getVersion());
    }

    /**
     * 記事エンティティを取得する。存在しない場合は例外をスローする。
     */
    private BlogPostEntity findPostOrThrow(Long id) {
        return postRepository.findById(id)
                .orElseThrow(() -> new BusinessException(CmsErrorCode.POST_NOT_FOUND));
    }
}
