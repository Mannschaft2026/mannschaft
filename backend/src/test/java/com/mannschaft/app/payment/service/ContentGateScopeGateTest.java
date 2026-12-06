package com.mannschaft.app.payment.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.organization.OrgErrorCode;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.payment.PaymentErrorCode;
import com.mannschaft.app.payment.spi.ContentGateTarget;
import com.mannschaft.app.team.TeamErrorCode;
import com.mannschaft.app.team.service.TeamService;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.annotation.Transactional;

import java.lang.reflect.Method;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * CMP-261125-2120 範囲B: 課金ゲート判定 API のスコープの門 {@link ContentGateScopeGate} の単体テスト（試練）。
 *
 * <p>チームは {@link TeamService#assertActiveTeamExists} → {@link ContentVisibilityChecker#canView}(TEAM)、
 * 組織は {@link OrganizationService#assertActiveOrganizationExists} → canView(ORGANIZATION) の順で評価し
 * （{@code BlogScopeAccessGuard#resolveVisible} の数値 ID 経路と同じ）、拒否・例外はすべて
 * {@link PaymentErrorCode#CONTENT_NOT_FOUND} に畳む（fail-closed・存在秘匿）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ContentGateScopeGate（CMP-261125-2120 範囲B）")
class ContentGateScopeGateTest {

    private static final Long VIEWER = 7L;
    private static final Long TEAM_ID = 3L;
    private static final Long ORG_ID = 9L;

    @Mock private TeamService teamService;
    @Mock private OrganizationService organizationService;
    @Mock private ContentVisibilityChecker visibilityChecker;

    private ContentGateScopeGate gate;

    @BeforeEach
    void setUp() {
        gate = new ContentGateScopeGate(teamService, organizationService, visibilityChecker);
    }

    // ── チーム ──────────────────────────────────────────────

    @Test
    @DisplayName("[P1/P7/P8] ACTIVE かつ可視のチームは通す（実在確認 → 可視判定の順）")
    void activeVisibleTeamPasses() {
        lenient().when(visibilityChecker.canView(ReferenceType.TEAM, TEAM_ID, VIEWER)).thenReturn(true);

        assertThatCode(() -> gate.assertVisible(teamTarget(), VIEWER)).doesNotThrowAnyException();

        InOrder order = inOrder(teamService, visibilityChecker);
        order.verify(teamService).assertActiveTeamExists(TEAM_ID);
        order.verify(visibilityChecker).canView(ReferenceType.TEAM, TEAM_ID, VIEWER);
        verifyNoInteractions(organizationService);
    }

    @Test
    @DisplayName("[P3/P6] 不在・論理削除・PROVISIONED のチーム（TEAM_001）は CONTENT_NOT_FOUND に畳み、可視判定へ進まない")
    void inactiveTeamIsContentNotFound() {
        doThrow(new BusinessException(TeamErrorCode.TEAM_001)).when(teamService).assertActiveTeamExists(TEAM_ID);

        assertContentNotFound(() -> gate.assertVisible(teamTarget(), VIEWER));
        verify(visibilityChecker, never()).canView(any(), any(), any());
    }

    @Test
    @DisplayName("[P5/P7/P9] 不可視のチーム（アーカイブ済み・公開範囲外）は CONTENT_NOT_FOUND")
    void invisibleTeamIsContentNotFound() {
        lenient().when(visibilityChecker.canView(ReferenceType.TEAM, TEAM_ID, VIEWER)).thenReturn(false);

        assertContentNotFound(() -> gate.assertVisible(teamTarget(), VIEWER));
    }

    @Test
    @DisplayName("[AC①] チームの実在確認・可視判定の例外は CONTENT_NOT_FOUND（fail-closed）")
    void teamExceptionsAreContentNotFound() {
        doThrow(new IllegalStateException("db down")).when(teamService).assertActiveTeamExists(TEAM_ID);
        assertContentNotFound(() -> gate.assertVisible(teamTarget(), VIEWER));

        lenient().doNothing().when(teamService).assertActiveTeamExists(4L);
        lenient().when(visibilityChecker.canView(ReferenceType.TEAM, 4L, VIEWER))
                .thenThrow(new IllegalStateException("resolver down"));
        assertContentNotFound(() -> gate.assertVisible(new ContentGateTarget(10L, 4L, null), VIEWER));
    }

    // ── 組織 ────────────────────────────────────────────────

    @Test
    @DisplayName("[N1/P10] ACTIVE かつ可視の組織は通す（実在確認 → 可視判定の順）")
    void activeVisibleOrganizationPasses() {
        lenient().when(visibilityChecker.canView(ReferenceType.ORGANIZATION, ORG_ID, VIEWER)).thenReturn(true);

        assertThatCode(() -> gate.assertVisible(orgTarget(), VIEWER)).doesNotThrowAnyException();

        InOrder order = inOrder(organizationService, visibilityChecker);
        order.verify(organizationService).assertActiveOrganizationExists(ORG_ID);
        order.verify(visibilityChecker).canView(ReferenceType.ORGANIZATION, ORG_ID, VIEWER);
        verifyNoInteractions(teamService);
    }

    @Test
    @DisplayName("[N2/N3] 不在・論理削除・PROVISIONED の組織（ORG_001）は CONTENT_NOT_FOUND に畳み、可視判定へ進まない")
    void inactiveOrganizationIsContentNotFound() {
        doThrow(new BusinessException(OrgErrorCode.ORG_001))
                .when(organizationService).assertActiveOrganizationExists(ORG_ID);

        assertContentNotFound(() -> gate.assertVisible(orgTarget(), VIEWER));
        verify(visibilityChecker, never()).canView(any(), any(), any());
    }

    @Test
    @DisplayName("[N4/N6] 不可視の組織（アーカイブ済み・PRIVATE の非所属）は CONTENT_NOT_FOUND")
    void invisibleOrganizationIsContentNotFound() {
        lenient().when(visibilityChecker.canView(ReferenceType.ORGANIZATION, ORG_ID, VIEWER)).thenReturn(false);

        assertContentNotFound(() -> gate.assertVisible(orgTarget(), VIEWER));
    }

    @Test
    @DisplayName("[AC①] 組織の実在確認・可視判定の例外は CONTENT_NOT_FOUND（fail-closed）")
    void organizationExceptionsAreContentNotFound() {
        doThrow(new IllegalStateException("db down"))
                .when(organizationService).assertActiveOrganizationExists(ORG_ID);
        assertContentNotFound(() -> gate.assertVisible(orgTarget(), VIEWER));

        lenient().when(visibilityChecker.canView(ReferenceType.ORGANIZATION, 11L, VIEWER))
                .thenThrow(new IllegalStateException("resolver down"));
        assertContentNotFound(() -> gate.assertVisible(new ContentGateTarget(10L, null, 11L), VIEWER));
    }

    // ── 不正な入力 ──────────────────────────────────────────

    @Test
    @DisplayName("[P14/AC①] スコープ無し・両方あり・null の target は CONTENT_NOT_FOUND（何も呼ばない）")
    void malformedTargetIsContentNotFound() {
        assertContentNotFound(() -> gate.assertVisible(new ContentGateTarget(10L, null, null), VIEWER));
        assertContentNotFound(() -> gate.assertVisible(new ContentGateTarget(10L, TEAM_ID, ORG_ID), VIEWER));
        assertContentNotFound(() -> gate.assertVisible(null, VIEWER));
        verifyNoInteractions(teamService, organizationService, visibilityChecker);
    }

    @Test
    @DisplayName("[設計] 門には @Transactional を付けない（取引の外で評価する）")
    void gateHasNoTransactional() {
        assertThat(ContentGateScopeGate.class.isAnnotationPresent(Transactional.class)).isFalse();
        assertThat(Arrays.stream(ContentGateScopeGate.class.getDeclaredMethods())
                .filter(m -> m.isAnnotationPresent(Transactional.class))
                .map(Method::getName)).isEmpty();
    }

    private static ContentGateTarget teamTarget() {
        return new ContentGateTarget(10L, TEAM_ID, null);
    }

    private static ContentGateTarget orgTarget() {
        return new ContentGateTarget(10L, null, ORG_ID);
    }

    private static void assertContentNotFound(ThrowingCallable action) {
        assertThatThrownBy(action)
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(PaymentErrorCode.CONTENT_NOT_FOUND);
    }
}
