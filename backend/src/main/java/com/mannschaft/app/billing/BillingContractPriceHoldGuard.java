package com.mannschaft.app.billing;

import com.mannschaft.app.common.BusinessException;

/** 契約価格の停止境界。決済・閲覧・解約と同額の決済者引継には適用しない。 */
public final class BillingContractPriceHoldGuard {
    private BillingContractPriceHoldGuard() { }

    /** 呼び出し元の書込みTX内で、契約行を作る前に検査する。 */
    public static void requireScopeSaleAllowed(BillingContractRepository repository,
            EntitlementScopeKind scopeKind, Long scopeId) {
        if (repository.lockPriceReconcileScope(scopeKind.name(), scopeId).isEmpty()) {
            // 停止の成立にはこのscope所有Customerが必須。旧経路の初回予約を妨げない。
            return;
        }
        boolean held;
        try {
            held = repository.findPriceReconcileHoldForUpdate(scopeKind.name(), scopeId).isPresent();
        } catch (RuntimeException failure) {
            throw mapNowaitFailure(failure);
        }
        if (held) {
            throw new BusinessException(EntitlementErrorCode.PRICE_NOT_SELLABLE);
        }
    }

    /** MySQL8のNOWAIT拒否だけを409へ写像し、別のDB障害はそのまま伝播する。 */
    static RuntimeException mapNowaitFailure(RuntimeException failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.sql.SQLException sql && sql.getErrorCode() == 3572) {
                return new BusinessException(EntitlementErrorCode.CHANGE_CONFLICT, failure);
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return failure;
    }

    /** 対象契約の行ロックを保持して呼ぶ。 */
    public static void requireAmountChangeAllowed(BillingContractEntity contract) {
        if (contract.getPriceReconcileReason() != null) {
            throw new BusinessException(EntitlementErrorCode.PRICE_NOT_SELLABLE);
        }
    }
}
