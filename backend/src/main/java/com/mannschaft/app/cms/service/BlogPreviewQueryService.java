package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.dto.BlogPreviewResponse;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.media.BlogBodyMediaResolver;
import com.mannschaft.app.cms.media.BlogMediaScope;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.MembersOnlyTeamQuery;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.payment.constant.ContentGateType;
import com.mannschaft.app.payment.dto.GateCheckResponse;
import com.mannschaft.app.payment.service.PaymentGateService;
import com.mannschaft.app.payment.spi.ContentGateTarget;
import com.mannschaft.app.team.service.TeamService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.regex.Pattern;

/**
 * ブログ記事プレビュー閲覧サービス（CMP-261202-1736。ログイン不要）。
 *
 * <p>外部レビュワー（アカウントを持たない人）がリンクだけで下書きを確認できるようにする。
 * 知っていること自体が認可の根拠（capability）なので、照合は次の順で行い、<b>どれか1つでも外れたら
 * 一律に {@link CmsErrorCode#POST_NOT_FOUND}（404 CMS_001）</b>を返す。外れた理由（期限切れ・無効化・
 * 公開済み・削除済み等）を応答から区別させない（存在オラクル対策）。</p>
 * <ol>
 *   <li>長さと形式（base64url・43 文字）— DB を引く前に弾く</li>
 *   <li>ハッシュ一致（{@code preview_token_hash} の一意索引の等値検索 1 本。論理削除済みの記事は自動で除外）</li>
 *   <li>期限 &gt; 現在時刻（ちょうど期限なら失効）</li>
 *   <li>状態が DRAFT または PENDING_REVIEW</li>
 *   <li>スコープが論理削除済み・PROVISIONED でない</li>
 *   <li>ペイウォール（公開閲覧と同等。未認証閲覧者として評価し、評価不能・存在秘匿は 404）</li>
 * </ol>
 * <p>トークンの平文はログに出さない。</p>
 *
 * <p><b>取引境界</b>: クラスに {@code @Transactional} は付けない。読取だけで、各 Repository・他ドメイン Service
 * の呼出しがそれぞれ自前の読取取引で完結する（記事は遅延ロード関連を持たない）。取引を張ると
 * D-3T（取引が他ドメインの Repository に届く）の番人に反する。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BlogPreviewQueryService {

    /** 金庫（{@code issueBase64Url}）が発行する形式: 32 バイトの base64url（パディング無し）= 43 文字。 */
    private static final Pattern TOKEN_FORMAT = Pattern.compile("^[A-Za-z0-9_-]{43}$");

    private final BlogPostRepository postRepository;
    private final SecretTokenVault secretTokenVault;
    private final TeamService teamService;
    /** 非公開チーム（メンバー限定）の判定。共通契約（common）だけを通して読む。 */
    private final MembersOnlyTeamQuery membersOnlyTeamQuery;
    private final OrganizationService organizationService;
    private final PaymentGateService paymentGateService;
    private final BlogBodyMediaResolver blogBodyMediaResolver;
    /** 業務ローカル時刻の壁時計。期限は発行時に同じ時計で書く。 */
    @Qualifier("wallClock")
    private final Clock wallClock;

    /**
     * 平文トークンから下書きの内容を引く。
     *
     * @param token 平文トークン
     * @return 公開用 DTO
     * @throws BusinessException 無効なトークンはすべて {@code CMS_001}（404）
     */
    public BlogPreviewResponse getPreview(String token) {
        return getPreview(token, LocalDateTime.now(wallClock));
    }

    /**
     * {@link #getPreview(String)} の、判定基準時刻を指定する版（期限の境界をテストで固定するため）。
     *
     * @param token 平文トークン
     * @param now   期限の判定基準時刻
     */
    public BlogPreviewResponse getPreview(String token, LocalDateTime now) {
        if (token == null || !TOKEN_FORMAT.matcher(token).matches()) {
            throw notFound();
        }
        BlogPostEntity post = postRepository.findByPreviewTokenHash(secretTokenVault.hash(token))
                .orElseThrow(BlogPreviewQueryService::notFound);
        LocalDateTime expiresAt = post.getPreviewTokenExpiresAt();
        // ちょうど期限は失効（期限 > 現在時刻 のときだけ有効）。
        if (expiresAt == null || !expiresAt.isAfter(now)) {
            throw notFound();
        }
        if (post.getStatus() != PostStatus.DRAFT && post.getStatus() != PostStatus.PENDING_REVIEW) {
            throw notFound();
        }
        assertScopeUsable(post);
        String body = resolveBodyMedia(post, applyPaywall(post));
        return new BlogPreviewResponse(post.getTitle(), body, expiresAt.atZone(wallClock.getZone()).toOffsetDateTime());
    }

    /** スコープが論理削除済み・PROVISIONED・非ACTIVE なら存在秘匿の 404。個人ブログ（スコープ無し）は通す。 */
    private void assertScopeUsable(BlogPostEntity post) {
        try {
            if (post.getTeamId() != null) {
                teamService.assertActiveTeamExists(post.getTeamId());
            } else if (post.getOrganizationId() != null) {
                organizationService.assertActiveOrganizationExists(post.getOrganizationId());
            }
        } catch (BusinessException e) {
            throw notFound();
        }
        // CMP-261124-0159 PR-Z3: 非公開チーム（MEMBERS_AND_ABOVE）の下書きは、発行済みの有効トークンでも
        // 不在トークンと同一の 404 にする（トークンの持ち主は在籍者とは限らないため、公開範囲を中身の上限にする）。
        if (post.getTeamId() != null
                && !membersOnlyTeamQuery.findMembersOnlyTeamIds(List.of(post.getTeamId())).isEmpty()) {
            throw notFound();
        }
    }

    /**
     * 本文のペイウォールを未認証閲覧者として評価する（公開閲覧と同等）。評価不能・存在秘匿（titleHidden）は 404、
     * 未課金は本文だけ null、それ以外は本文を返す。
     */
    private String applyPaywall(BlogPostEntity post) {
        GateCheckResponse gate;
        try {
            gate = paymentGateService.checkAccess(ContentGateType.POST, post.getId(), null,
                    new ContentGateTarget(post.getId(), post.getTeamId(), post.getOrganizationId()));
        } catch (Exception e) {
            log.warn("ペイウォール判定失敗（プレビュー）: postId={} → fail-closed", post.getId(), e);
            throw notFound();
        }
        if (gate == null || (!gate.isAccessible() && gate.isTitleHidden())) {
            throw notFound();
        }
        return gate.isAccessible() ? post.getBody() : null;
    }

    /** 表示経路の本文について、生の r2Key を署名付き表示 URL へ解決する（マスクされた本文は解決しない）。 */
    private String resolveBodyMedia(BlogPostEntity post, String body) {
        if (body == null) {
            return null;
        }
        BlogMediaScope scope = BlogMediaScope.of(post.getTeamId(), post.getOrganizationId(), post.getUserId());
        if (scope == null) {
            log.warn("本文メディア: 記事のスコープを判定できないため解決を見送る: postId={}", post.getId());
            return body;
        }
        return blogBodyMediaResolver.resolveBody(body, scope.scopeType(), scope.scopeId(), post.getId());
    }

    private static BusinessException notFound() {
        return new BusinessException(CmsErrorCode.POST_NOT_FOUND);
    }
}
