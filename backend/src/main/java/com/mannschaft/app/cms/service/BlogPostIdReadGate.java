package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.payment.constant.ContentGateType;
import com.mannschaft.app.payment.dto.GateCheckResponse;
import com.mannschaft.app.payment.service.PaymentGateService;
import com.mannschaft.app.payment.spi.ContentGateTarget;
import com.mannschaft.app.team.service.TeamService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * ブログ記事を ID で引く経路の読取の門（CMP-261125-2120）。
 *
 * <p>記事 ID を直打ちする経路（みたよ！・公開コメント）は、記事を slug で引く詳細経路と違って
 * スコープ（チーム/組織）の門と有料ゲートを通っていなかった。そのため「スコープが見えない」
 * 「スコープがアーカイブ・削除・PROVISIONED」「titleHidden の有料ゲートで未課金」の記事でも
 * 成功応答を返し、その ID の記事が存在することが分かった（存在オラクル）。本クラスは
 * slug 詳細・公開ページ詳細と同じ判定を ID 経路に与え、拒否はすべて呼び出し側の「不存在」応答に畳む
 * （status・error.code・error.message の完全一致。docs/security/01 §3.3.2）。判定できないときは拒否する（fail-closed）。</p>
 *
 * <ul>
 *   <li>{@link #assertReadableById}: ログイン後の記事詳細（{@code GET /api/v1/blog/posts/{slug}}）と同じ判定。
 *       拒否は記事の不存在と同一の {@link CmsErrorCode#POST_NOT_FOUND}（404 CMS_001）。</li>
 *   <li>{@link #isPublicCommentTarget}: 未ログイン公開ページの記事詳細
 *       （{@code GET /api/v1/public/(teams|organizations)/{id}/posts/{postId}}）と同じ判定。
 *       呼び出し側が不存在と同一の応答を返す。</li>
 * </ul>
 *
 * <p><b>なぜ {@code @Transactional} を付けないのか</b>: 判定は他ドメイン（team / organization / payment /
 * F00 Resolver 経由の auth）の Service をそれぞれの取引で呼ぶ。cms や publicview の書込取引の中から呼ぶと、
 * 取引がドメインの外へ越境する（D-3T 番人、CLAUDE.md DB 設計の原則 #5）。呼び出し側は取引の外で本クラスを呼び、
 * 通ったあとに自ドメインの取引で書き込む。{@link BlogScopeAccessGuard} と同じ方式である。</p>
 *
 * <p>判定と書込の間に状態が変わる競合（判定直後にスコープが非公開化される等）は、slug 詳細の門と同じく許容する。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BlogPostIdReadGate {

    private final BlogPostRepository postRepository;
    private final BlogScopeAccessGuard scopeAccessGuard;
    private final ContentVisibilityChecker contentVisibilityChecker;
    private final TeamService teamService;
    private final OrganizationService organizationService;
    private final PaymentGateService paymentGateService;
    private final AccessControlService accessControlService;

    /**
     * ログイン後の記事詳細と同じ条件で、閲覧者が記事を読めることを確認する。
     *
     * <ol>
     *   <li>記事が実在し未削除であること</li>
     *   <li>記事のスコープ（チーム優先→組織）が実在・ACTIVE（PROVISIONED でない）・未削除で、閲覧者がスコープを
     *       見られること（F00 TEAM/ORGANIZATION。アーカイブ済みは SYSTEM_ADMIN のみ）。
     *       判定は slug 詳細が使う {@link BlogScopeAccessGuard#resolveVisibleScopeForDetail} そのもの。</li>
     *   <li>記事自体を見られること（F00 BLOG_POST）</li>
     *   <li>titleHidden の有料ゲートを満たしていること（SYSTEM_ADMIN だけが迂回できる。
     *       {@code titleHidden=false} のロック中記事は通す）</li>
     * </ol>
     *
     * @param postId       記事ID
     * @param viewerUserId 閲覧者ID（未認証は null）
     * @throws BusinessException 上のいずれかを満たさない（{@link CmsErrorCode#POST_NOT_FOUND}、404）
     */
    public void assertReadableById(Long postId, Long viewerUserId) {
        BlogPostEntity post = postRepository.findById(postId)
                .orElseThrow(() -> new BusinessException(CmsErrorCode.POST_NOT_FOUND));
        // スコープの門（slug 詳細と同一の判定）。拒否は POST_NOT_FOUND に畳まれる。
        scopeAccessGuard.resolveVisibleScopeForDetail(
                toIdString(post.getTeamId()), toIdString(post.getOrganizationId()), viewerUserId);
        // 記事自体の F00 判定。閲覧不可・不在は POST_NOT_FOUND に畳まれる。
        BlogPostViewAccessGuard.assertCanViewOrNotFound(contentVisibilityChecker, postId, viewerUserId);
        if (isSystemAdmin(viewerUserId)) {
            return;
        }
        if (isHiddenByPaywall(post, viewerUserId)) {
            throw new BusinessException(CmsErrorCode.POST_NOT_FOUND);
        }
    }

    /**
     * 未ログイン公開ページの記事詳細と同じ条件で、記事が公開コメントの対象になれるかを判定する。
     *
     * <ol>
     *   <li>記事が実在し未削除で、{@code visibility=PUBLIC}・{@code status=PUBLISHED}・{@code public_visible=true}</li>
     *   <li>記事のスコープ（チーム優先→組織）が公開状態（PUBLIC・ACTIVE・未アーカイブ・未削除。
     *       {@code findPublicTeamById}/{@code findPublicOrganizationById} と同一）。
     *       チームも組織も持たない個人記事は公開ページに出ないので対象外。</li>
     *   <li>titleHidden の有料ゲートを満たしていること（SYSTEM_ADMIN だけが迂回できる）</li>
     * </ol>
     *
     * @param postId       記事ID
     * @param viewerUserId 閲覧者ID（未認証は null）
     * @return 対象になれるなら true。呼び出し側は false を不存在と同一の応答にすること
     */
    public boolean isPublicCommentTarget(Long postId, Long viewerUserId) {
        Optional<BlogPostEntity> found = postRepository.findById(postId);
        if (found.isEmpty()) {
            return false;
        }
        BlogPostEntity post = found.get();
        if (post.getVisibility() != Visibility.PUBLIC
                || post.getStatus() != PostStatus.PUBLISHED
                || !post.isPublicVisible()) {
            return false;
        }
        if (!isPublicScope(post)) {
            return false;
        }
        if (isSystemAdmin(viewerUserId)) {
            return true;
        }
        return !isHiddenByPaywall(post, viewerUserId);
    }

    private boolean isPublicScope(BlogPostEntity post) {
        if (post.getTeamId() != null) {
            return teamService.findPublicTeamNameById(post.getTeamId()).isPresent();
        }
        if (post.getOrganizationId() != null) {
            return organizationService.findPublicOrganizationNameById(post.getOrganizationId()).isPresent();
        }
        // 個人記事は公開ページ（チーム/組織配下）に出ない。
        return false;
    }

    private boolean isSystemAdmin(Long viewerUserId) {
        return viewerUserId != null && accessControlService.isSystemAdmin(viewerUserId);
    }

    /**
     * titleHidden の有料ゲートで隠すべきか。記事詳細のペイウォール（{@code BlogPostService#applyPaywallMask}・
     * 公開詳細の {@code applyPaywallToPublicDetail}）と同じく、判定不能（null・例外）も隠す（fail-closed）。
     * {@code titleHidden=false} で未課金（ロック中）の記事は隠さない（詳細もタイトルは返す）。
     */
    private boolean isHiddenByPaywall(BlogPostEntity post, Long viewerUserId) {
        GateCheckResponse gate;
        try {
            gate = paymentGateService.checkAccess(ContentGateType.POST, post.getId(), viewerUserId,
                    new ContentGateTarget(post.getId(), post.getTeamId(), post.getOrganizationId()));
        } catch (RuntimeException e) {
            log.warn("ペイウォール判定失敗（記事の ID 経路）: postId={} → fail-closed", post.getId(), e);
            return true;
        }
        if (gate == null) {
            return true;
        }
        return !gate.isAccessible() && gate.isTitleHidden();
    }

    private static String toIdString(Long id) {
        return id == null ? null : id.toString();
    }
}
