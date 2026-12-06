package com.mannschaft.app.payment.service;

import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.payment.spi.ContentGateTarget;
import com.mannschaft.app.team.service.TeamService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 課金ゲート判定 API（{@code GET /api/v1/content-gates/check}）で、コンテンツの所有スコープ（チーム／組織）の
 * 状態・可視性を確かめる門（CMP-261125-2120 範囲B）。
 *
 * <p>試練段の骨格。挙動は出陣段で実装する（拒否・例外はすべて {@code PaymentErrorCode.CONTENT_NOT_FOUND}）。
 * {@code @Transactional} は付けない。</p>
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
        throw new UnsupportedOperationException("CMP-261125-2120: 出陣段で実装する");
    }
}
