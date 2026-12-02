package com.mannschaft.app.payment.service;

import org.springframework.stereotype.Service;

/**
 * 受益者スコープ適格の判定（CMP-261202-0850）。試練（red）用のスケルトン。実装は green コミットで入れる。
 */
@Service
public class PaymentBeneficiaryEligibilityGate {

    /** 受益者が項目スコープの適格者か（スケルトン）。 */
    public boolean isBeneficiaryEligible(Long beneficiaryUserId, Long teamId, Long organizationId) {
        return true;
    }

    /** 受益者非適格なら PAYMENT_ITEM_NOT_FOUND（スケルトン）。 */
    public void requireBeneficiaryEligible(Long beneficiaryUserId, Long teamId, Long organizationId) {
    }

    /** 閲覧者本人または保護者として子が適格か（スケルトン）。 */
    public boolean canViewAsBeneficiaryOrGuardian(Long viewerUserId, Long teamId, Long organizationId) {
        return true;
    }
}
