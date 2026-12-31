package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.shiftbudget.ShiftBudgetErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class ShiftBudgetScopeAccessPolicyTest {

    private static final long USER_ID = 100L;
    private static final long ORGANIZATION_ID = 1L;

    @Mock
    private AccessControlService accessControlService;
    @Mock
    private ScopeContentAccessGate scopeContentAccessGate;

    @Test
    void 他組織または未所属はBUDGET_VIEWを拒否する() {
        given(scopeContentAccessGate.canAccessScopeContent(USER_ID, ORGANIZATION_ID, "ORGANIZATION"))
                .willReturn(false);

        var policy = new ShiftBudgetScopeAccessPolicy(accessControlService, scopeContentAccessGate);

        assertThatThrownBy(() -> policy.requireBudgetView(USER_ID, ORGANIZATION_ID))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ShiftBudgetErrorCode.BUDGET_VIEW_REQUIRED);
        verify(scopeContentAccessGate).canAccessScopeContent(USER_ID, ORGANIZATION_ID, "ORGANIZATION");
    }

    @Test
    void 実所属とBUDGET_VIEWが揃ったとき参照を許可する() {
        given(scopeContentAccessGate.canAccessScopeContent(USER_ID, ORGANIZATION_ID, "ORGANIZATION"))
                .willReturn(true);
        given(accessControlService.hasPermission(eq(USER_ID), eq(ORGANIZATION_ID), eq("ORGANIZATION"), eq("BUDGET_VIEW")))
                .willReturn(true);

        var policy = new ShiftBudgetScopeAccessPolicy(accessControlService, scopeContentAccessGate);

        policy.requireBudgetView(USER_ID, ORGANIZATION_ID);

        verify(scopeContentAccessGate).canAccessScopeContent(USER_ID, ORGANIZATION_ID, "ORGANIZATION");
        verify(accessControlService).hasPermission(USER_ID, ORGANIZATION_ID, "ORGANIZATION", "BUDGET_VIEW");
    }

    @Test
    void 実所属があってもBUDGET_VIEW不足は拒否する() {
        given(scopeContentAccessGate.canAccessScopeContent(USER_ID, ORGANIZATION_ID, "ORGANIZATION"))
                .willReturn(true);
        given(accessControlService.hasPermission(eq(USER_ID), eq(ORGANIZATION_ID), eq("ORGANIZATION"), eq("BUDGET_VIEW")))
                .willReturn(false);

        var policy = new ShiftBudgetScopeAccessPolicy(accessControlService, scopeContentAccessGate);

        assertThatThrownBy(() -> policy.requireBudgetView(USER_ID, ORGANIZATION_ID))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ShiftBudgetErrorCode.BUDGET_VIEW_REQUIRED);
    }

    @Test
    void 実所属とBUDGET_ADMINが揃ったときだけ変更を許可する() {
        given(scopeContentAccessGate.canAccessScopeContent(USER_ID, ORGANIZATION_ID, "ORGANIZATION"))
                .willReturn(true);
        given(accessControlService.hasPermission(eq(USER_ID), eq(ORGANIZATION_ID), eq("ORGANIZATION"), eq("BUDGET_ADMIN")))
                .willReturn(true);

        var policy = new ShiftBudgetScopeAccessPolicy(accessControlService, scopeContentAccessGate);

        policy.requireBudgetAdmin(USER_ID, ORGANIZATION_ID);

        verify(scopeContentAccessGate).canAccessScopeContent(USER_ID, ORGANIZATION_ID, "ORGANIZATION");
        verify(accessControlService).hasPermission(USER_ID, ORGANIZATION_ID, "ORGANIZATION", "BUDGET_ADMIN");
    }
}
