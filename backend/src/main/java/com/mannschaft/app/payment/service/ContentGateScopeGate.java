package com.mannschaft.app.payment.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.payment.PaymentErrorCode;
import com.mannschaft.app.payment.spi.ContentGateTarget;
import com.mannschaft.app.team.service.TeamService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 課金ゲート判定 API（{@code GET /api/v1/content-gates/check}）で、コンテンツの所有スコープ（チーム／組織）の
 * 状態・可視性を確かめる門（CMP-261125-2120 範囲B）。
 *
 * <p>評価は {@code BlogScopeAccessGuard#resolveVisible} の数値 ID 経路と同じ順で行う。</p>
 * <ol>
 *   <li>チーム: {@link TeamService#assertActiveTeamExists}（不在・論理削除・PROVISIONED 等の非 ACTIVE を拒否）→
 *       {@link ContentVisibilityChecker#canView}({@link ReferenceType#TEAM})（アーカイブ・公開範囲を F00 で判定）</li>
 *   <li>組織: {@link OrganizationService#assertActiveOrganizationExists} →
 *       {@link ContentVisibilityChecker#canView}({@link ReferenceType#ORGANIZATION})</li>
 * </ol>
 * <p>拒否・判定中の例外（{@link BusinessException} を含むすべての {@link RuntimeException}）は、不在 ID と区別できないよう
 * {@link PaymentErrorCode#CONTENT_NOT_FOUND} に畳む（fail-closed・存在秘匿）。スコープ無し・両方あり・null の target も同じ。</p>
 *
 * <p><b>{@code @Transactional} を付けない理由</b>: 判定はチーム／組織ドメインの公開 Service と F00 に委ね、
 * それぞれ自前の読み取りトランザクションで評価させる。payment のトランザクションを他ドメインへ越境させない（D-3T）。</p>
 */
@Component
@RequiredArgsConstructor
public class ContentGateScopeGate {

    private final TeamService teamService;
    private final OrganizationService organizationService;
    private final ContentVisibilityChecker visibilityChecker;

    /**
     * スコープが実在・ACTIVE・閲覧者に可視であることを確かめる。
     *
     * @param target       コンテンツの所有スコープ（チームと組織のどちらか一方だけを持つこと）
     * @param viewerUserId 閲覧者
     * @throws com.mannschaft.app.common.BusinessException 不在・PROVISIONED・論理削除・不可視・判定中の例外
     *                                                     （すべて {@code CONTENT_NOT_FOUND}）
     */
    public void assertVisible(ContentGateTarget target, Long viewerUserId) {
        if (target == null || !target.hasExactlyOneScope()) {
            throw new BusinessException(PaymentErrorCode.CONTENT_NOT_FOUND);
        }
        final boolean visible;
        try {
            if (target.teamId() != null) {
                teamService.assertActiveTeamExists(target.teamId());
                visible = visibilityChecker.canView(ReferenceType.TEAM, target.teamId(), viewerUserId);
            } else {
                organizationService.assertActiveOrganizationExists(target.organizationId());
                visible = visibilityChecker.canView(ReferenceType.ORGANIZATION, target.organizationId(), viewerUserId);
            }
        } catch (RuntimeException e) {
            // 不在・論理削除・PROVISIONED・判定障害の区別を応答に出さない（存在秘匿・fail-closed）
            throw new BusinessException(PaymentErrorCode.CONTENT_NOT_FOUND, e);
        }
        if (!visible) {
            throw new BusinessException(PaymentErrorCode.CONTENT_NOT_FOUND);
        }
    }
}
