package com.mannschaft.app.repairplan;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.repairplan.controller.RepairPlanDashboardController;
import com.mannschaft.app.repairplan.controller.RepairPlanQuoteKanbanController;
import com.mannschaft.app.repairplan.controller.RepairPlanTimelineController;
import com.mannschaft.app.repairplan.service.BoardHandoverPackService;
import com.mannschaft.app.repairplan.service.RepairPlanItemService;
import com.mannschaft.app.repairplan.service.RepairPlanQuoteKanbanService;
import com.mannschaft.app.repairplan.service.RepairPlanScenarioService;
import com.mannschaft.app.repairplan.service.TeamMemberTermService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * CMP-261124-0159 PR-W1: 修繕計画（F08.8）の読み取りは共通の門（{@link ScopeContentAccessGate}）を通る（AC-0159-25）。
 *
 * <p>読み取り入口が従来の在籍確認（checkMembership / isMember）を直接呼ばず、門の checkScopeContentAccess に
 * 委ねることを固定する。相見積もりカンバンの SYSTEM_ADMIN 横断閲覧は従来どおり（本 PR で変えない。F00 §20.2 規則 6）。
 * HTTP の 8 区分は RepairplanScopeContentAccessMatrixIT。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261124-0159 PR-W1 repairplan の読み取りは共通の門を通る（AC-0159-25）")
class RepairPlanScopeContentGateTest {

    private static final Long USER = 11L;
    private static final Long TEAM = 22L;
    private static final Long ORG = 33L;
    private static final String TEAM_TYPE = "TEAM";

    @Mock private ScopeContentAccessGate scopeContentAccessGate;
    @Mock private AccessControlService accessControlService;
    @Mock private RepairPlanQuoteKanbanService kanbanService;
    @InjectMocks private RepairPlanItemService itemService;
    @InjectMocks private RepairPlanScenarioService scenarioService;
    @InjectMocks private BoardHandoverPackService packService;
    @InjectMocks private TeamMemberTermService termService;
    @InjectMocks private RepairPlanDashboardController dashboardController;
    @InjectMocks private RepairPlanTimelineController timelineController;
    @InjectMocks private RepairPlanQuoteKanbanController kanbanController;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(USER.toString(), null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private void denyRead() {
        doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .when(scopeContentAccessGate).checkScopeContentAccess(USER, TEAM, TEAM_TYPE);
    }

    private static void assertForbidden(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002);
    }

    private void verifyLegacyMembershipNotUsed() {
        verify(accessControlService, never()).checkMembership(any(), any(), any());
        verify(accessControlService, never()).isMember(any(), any(), any());
    }

    @Test
    @DisplayName("修繕項目の一覧・詳細は門が拒否したら COMMON_002")
    void 修繕項目は門を通る() {
        denyRead();
        assertForbidden(() -> itemService.list(TEAM, TEAM_TYPE, ORG, null, PageRequest.of(0, 20), USER));
        assertForbidden(() -> itemService.get(UUID.randomUUID(), ORG, TEAM_TYPE, TEAM, USER));
        verifyLegacyMembershipNotUsed();
    }

    @Test
    @DisplayName("シナリオ一覧・シミュレーションは門が拒否したら COMMON_002")
    void シナリオは門を通る() {
        denyRead();
        assertForbidden(() -> scenarioService.listScenarios(TEAM_TYPE, TEAM, ORG));
        assertForbidden(() -> scenarioService.simulate(TEAM_TYPE, TEAM, ORG, null));
        verifyLegacyMembershipNotUsed();
    }

    @Test
    @DisplayName("申し送りパック一覧は門が拒否したら COMMON_002")
    void 申し送りパックは門を通る() {
        denyRead();
        assertForbidden(() -> packService.listPacks(TEAM_TYPE, TEAM, ORG));
        verifyLegacyMembershipNotUsed();
    }

    @Test
    @DisplayName("理事任期の一覧・詳細は門が拒否したら COMMON_002")
    void 理事任期は門を通る() {
        denyRead();
        assertForbidden(() -> termService.listTerms(TEAM, ORG));
        assertForbidden(() -> termService.getTerm(UUID.randomUUID(), TEAM, ORG));
        verifyLegacyMembershipNotUsed();
    }

    @Test
    @DisplayName("ダッシュボード・タイムラインの入口は門が拒否したら COMMON_002")
    void ダッシュボードとタイムラインは門を通る() {
        denyRead();
        assertForbidden(() -> dashboardController.getDashboard("teams", TEAM));
        assertForbidden(() -> timelineController.getTimeline("teams", TEAM, null, null));
        verifyLegacyMembershipNotUsed();
    }

    @Test
    @DisplayName("相見積もりカンバンの閲覧は SYSTEM_ADMIN を従来どおり通し、それ以外は門が拒否したら COMMON_002")
    void カンバンはSYSTEM_ADMINを従来どおり通し他は門を通る() {
        UUID kanban = UUID.randomUUID();
        when(accessControlService.isSystemAdmin(USER)).thenReturn(true);
        assertThatCode(() -> kanbanController.getKanban("teams", TEAM, kanban, ORG)).doesNotThrowAnyException();
        verifyNoInteractions(scopeContentAccessGate);

        when(accessControlService.isSystemAdmin(USER)).thenReturn(false);
        denyRead();
        assertForbidden(() -> kanbanController.getKanban("teams", TEAM, kanban, ORG));
        verifyLegacyMembershipNotUsed();
    }
}
