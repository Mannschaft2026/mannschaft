package com.mannschaft.app.billing;

import com.mannschaft.app.auth.service.UserRowLockService;
import com.mannschaft.app.auth.service.UserRowLockService.UserState;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
@DisplayName("契約変更トランザクションの課金認可再確認")
class BillingOperationAuthorizerTest {

    @Mock private UserRowLockService userRowLockService;
    @Mock private BillingAccessRepository billingAccessRepository;

    @Test
    @DisplayName("TEAMは操作者行を先にロックしてから現在権限を照会する")
    void team_locksOperatorBeforeAuthorizationQuery() {
        given(userRowLockService.lock(10L)).willReturn(UserState.ACTIVE);
        given(billingAccessRepository.existsAdmin(10L, EntitlementScopeKind.TEAM, 20L))
                .willReturn(false);
        given(billingAccessRepository.existsDeputyPermissionGroup(
                10L, EntitlementScopeKind.TEAM, 20L, "MANAGE_TEAM_BILLING"))
                .willReturn(true);

        assertThatCode(() -> authorizer().requireCanManage(
                10L, EntitlementScopeKind.TEAM, 20L)).doesNotThrowAnyException();

        InOrder order = inOrder(userRowLockService, billingAccessRepository);
        order.verify(userRowLockService).lock(10L);
        order.verify(billingAccessRepository)
                .lockAssignedPermissionGroups(10L, EntitlementScopeKind.TEAM, 20L);
        order.verify(billingAccessRepository).existsAdmin(10L, EntitlementScopeKind.TEAM, 20L);
        order.verify(billingAccessRepository).existsDeputyPermissionGroup(
                10L, EntitlementScopeKind.TEAM, 20L, "MANAGE_TEAM_BILLING");
    }

    @Test
    @DisplayName("ORGで現在権限がなければSYSTEM_ADMIN authorityに関係なく拒否する")
    void organization_withoutCurrentScopeGrant_isDenied() {
        given(userRowLockService.lock(10L)).willReturn(UserState.ACTIVE);
        given(billingAccessRepository.existsAdmin(10L, EntitlementScopeKind.ORG, 20L))
                .willReturn(false);
        given(billingAccessRepository.existsDeputyPermissionGroup(
                10L, EntitlementScopeKind.ORG, 20L, "MANAGE_ORGANIZATION_BILLING"))
                .willReturn(false);

        assertThatThrownBy(() -> authorizer().requireCanManage(
                10L, EntitlementScopeKind.ORG, 20L)).isInstanceOf(BusinessException.class);

        verify(userRowLockService).lock(10L);
    }

    @Test
    @DisplayName("USERは操作者本人だけを許可しrepositoryへ短絡しない")
    void user_allowsOnlySelfAfterLock() {
        given(userRowLockService.lock(10L)).willReturn(UserState.ACTIVE);
        assertThatCode(() -> authorizer().requireCanManage(
                10L, EntitlementScopeKind.USER, 10L)).doesNotThrowAnyException();
        assertThatThrownBy(() -> authorizer().requireCanManage(
                10L, EntitlementScopeKind.USER, 11L)).isInstanceOf(BusinessException.class);

        verify(userRowLockService, org.mockito.Mockito.times(2)).lock(10L);
        verifyNoInteractions(billingAccessRepository);
    }

    @Test
    void 本人でも退会済みや不存在なら契約を操作できない() {
        given(userRowLockService.lock(10L)).willReturn(UserState.INELIGIBLE_EXISTING, UserState.ABSENT);

        for (int retry = 0; retry < 2; retry++) {
            assertThatThrownBy(() -> authorizer().requireCanManage(10L, EntitlementScopeKind.USER, 10L))
                    .isInstanceOf(BusinessException.class);
        }
        verifyNoInteractions(billingAccessRepository);
    }

    @Test
    void 引継ぎは現役利用者行をロックして対象スコープの厳密ADMINを確認する() {
        given(userRowLockService.lock(10L)).willReturn(UserState.ACTIVE);
        given(billingAccessRepository.existsCurrentAdminUnderLock(10L, EntitlementScopeKind.ORG, 20L))
                .willReturn(true);

        authorizer().requireCurrentHandoverAdmin(10L, EntitlementScopeKind.ORG, 20L, 11L);

        InOrder order = inOrder(userRowLockService, billingAccessRepository);
        order.verify(userRowLockService).lock(10L);
        order.verify(billingAccessRepository).existsCurrentAdminUnderLock(10L, EntitlementScopeKind.ORG, 20L);
        order.verifyNoMoreInteractions();
    }

    @Test
    void 引継ぎは旧担当と退会者と対象スコープのADMINでない利用者を拒否する() {
        given(userRowLockService.lock(10L)).willReturn(UserState.INELIGIBLE_EXISTING, UserState.ACTIVE);

        for (long oldPayer : new long[] {10L, 11L, 11L}) {
            assertThatThrownBy(() -> authorizer().requireCurrentHandoverAdmin(10L, EntitlementScopeKind.TEAM, 20L, oldPayer))
                    .isInstanceOfSatisfying(BusinessException.class, failure -> assertThat(failure.getErrorCode())
                            .isEqualTo(EntitlementErrorCode.HANDOVER_NOT_ELIGIBLE_ACCEPTOR));
        }
        InOrder order = inOrder(userRowLockService, billingAccessRepository);
        order.verify(userRowLockService, org.mockito.Mockito.times(2)).lock(10L);
        order.verify(billingAccessRepository).existsCurrentAdminUnderLock(10L, EntitlementScopeKind.TEAM, 20L);
        order.verifyNoMoreInteractions();
    }

    @Test
    void 差し戻しの見積でも同じ範囲の現役管理者だけを許可する() {
        given(billingAccessRepository.existsDeputyPermissionGroup(
                10L, EntitlementScopeKind.TEAM, 20L, "MANAGE_TEAM_BILLING")).willReturn(true);

        authorizer().requireCanPreviewHandoverReversion(10L, EntitlementScopeKind.TEAM, 20L);
        assertThatThrownBy(() -> authorizer().requireCanPreviewHandoverReversion(
                10L, EntitlementScopeKind.TEAM, 21L))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getErrorCode())
                        .isEqualTo(CommonErrorCode.COMMON_002));
        assertThatThrownBy(() -> authorizer().requireCanPreviewHandoverReversion(
                10L, EntitlementScopeKind.USER, 10L)).isInstanceOf(BusinessException.class);

        verifyNoInteractions(userRowLockService);
        verify(billingAccessRepository, never()).lockAssignedPermissionGroups(10L, EntitlementScopeKind.TEAM, 20L);
    }

    private BillingOperationAuthorizer authorizer() {
        return new BillingOperationAuthorizer(userRowLockService, billingAccessRepository);
    }
}
