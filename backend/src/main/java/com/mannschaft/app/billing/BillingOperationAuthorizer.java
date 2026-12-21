package com.mannschaft.app.billing;

import com.mannschaft.app.auth.service.UserRowLockService;
import com.mannschaft.app.auth.service.UserRowLockService.UserState;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 契約変更トランザクションを権限解除と直列化し、commit対象の操作者権限を再確認する。 */
@Component
@RequiredArgsConstructor
public class BillingOperationAuthorizer {

    private static final String TEAM_PERMISSION = "MANAGE_TEAM_BILLING";
    private static final String ORGANIZATION_PERMISSION = "MANAGE_ORGANIZATION_BILLING";

    private final UserRowLockService userRowLockService;
    private final BillingAccessRepository billingAccessRepository;

    /**
     * 呼び出し元の書込トランザクション内で操作者行を先にロックし、現在権限を再確認する。
     * 権限解除側も対象ユーザー行を先にロックするため、解除commitとの順序が一意になる。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void requireCanManage(
            Long operatorUserId,
            EntitlementScopeKind scopeKind,
            Long scopeId) {
        if (!canManageUnderLock(operatorUserId, scopeKind, scopeId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /** 失権を業務状態へ記録する呼び出し元向け。同じロックと権限判定を使う。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean canManageUnderLock(Long operatorUserId, EntitlementScopeKind scopeKind, Long scopeId) {
        if (operatorUserId == null || scopeKind == null || scopeId == null
                || userRowLockService.lock(operatorUserId) != UserState.ACTIVE) {
            return false;
        }
        if (scopeKind != EntitlementScopeKind.USER) {
            billingAccessRepository.lockAssignedPermissionGroups(operatorUserId, scopeKind, scopeId);
        }

        return scopeKind == EntitlementScopeKind.USER ? operatorUserId.equals(scopeId)
                : hasScopeManagementGrant(operatorUserId, scopeKind, scopeId);
    }

    /** 引継ぎの見積専用。現役のADMIN又は課金を委任されたDEPUTY_ADMINを読み取りで確認する。 */
    void requireCanPreviewHandoverReversion(Long operatorUserId, EntitlementScopeKind scopeKind, Long scopeId) {
        if (operatorUserId == null || scopeKind == null || scopeId == null
                || !hasScopeManagementGrant(operatorUserId, scopeKind, scopeId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    private boolean hasScopeManagementGrant(Long operatorUserId, EntitlementScopeKind scopeKind, Long scopeId) {
        return switch (scopeKind) {
            case USER -> false;
            case TEAM -> billingAccessRepository.existsAdmin(operatorUserId, scopeKind, scopeId)
                    || billingAccessRepository.existsDeputyPermissionGroup(
                    operatorUserId, scopeKind, scopeId, TEAM_PERMISSION);
            case ORG -> billingAccessRepository.existsAdmin(operatorUserId, scopeKind, scopeId)
                    || billingAccessRepository.existsDeputyPermissionGroup(
                    operatorUserId, scopeKind, scopeId, ORGANIZATION_PERMISSION);
        };
    }

    /** 引継ぎの承諾は、書込みトランザクションで確定時点の他の現役ADMINに限る。 */
    @Transactional(propagation = Propagation.MANDATORY)
    void requireCurrentHandoverAdmin(Long operatorUserId, EntitlementScopeKind scopeKind,
                                     Long scopeId, Long oldPayerUserId) {
        if (operatorUserId == null || operatorUserId.equals(oldPayerUserId) || scopeId == null
                || (scopeKind != EntitlementScopeKind.TEAM && scopeKind != EntitlementScopeKind.ORG)
                || userRowLockService.lock(operatorUserId) != UserState.ACTIVE
                || !billingAccessRepository.existsCurrentAdminUnderLock(operatorUserId, scopeKind, scopeId)) {
            throw new BusinessException(EntitlementErrorCode.HANDOVER_NOT_ELIGIBLE_ACCEPTOR);
        }
    }
}
