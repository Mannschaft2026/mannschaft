package com.mannschaft.app.payment.service;

import com.mannschaft.app.auth.service.ParentalConsentService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.family.service.CareLinkService;
import com.mannschaft.app.payment.MembershipBillingErrorCode;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** カート単位で現在の権原を評価する。判定結果はリクエストを越えて保持しない。 */
@Service
@RequiredArgsConstructor
class BatchPurchasability {
    private final ParentalConsentService parents;
    private final CareLinkService care;
    private final PaymentItemService items;
    private final PaymentBeneficiaryEligibilityGate eligibility;

    Map<MemberPaymentBatchApprovalService.Selection, String> require(
            List<MemberPaymentBatchApprovalService.Selection> selections, Long payer) {
        Set<Long> guardians = new HashSet<>();
        if (selections.stream().anyMatch(s -> !s.beneficiaryUserId().equals(payer))) {
            guardians.addAll(parents.listApprovedChildUserIds(payer));
            guardians.addAll(care.listActiveParentWatchedRecipientIds(payer));
        }
        // 項目の存在を調べる前に全受益者の権原を検証する。
        for (var selection : selections) {
            if (payer == null || (!payer.equals(selection.beneficiaryUserId())
                    && !guardians.contains(selection.beneficiaryUserId()))) {
                throw new BusinessException(MembershipBillingErrorCode.MEMBERSHIP_PAYER_NOT_AUTHORIZED);
            }
        }
        Map<MemberPaymentBatchApprovalService.Selection, String> scopes = new HashMap<>();
        Map<MemberPaymentBatchApprovalService.Selection, PaymentBeneficiaryEligibilityGate.EligibilitySubject> subjects = new HashMap<>();
        for (var selection : selections) {
            var item = items.findByIdOrThrow(selection.paymentItemId());
            Long team = item.getTeamId();
            Long org = item.getOrganizationId();
            subjects.put(selection, new PaymentBeneficiaryEligibilityGate.EligibilitySubject(selection.beneficiaryUserId(), team, org));
            scopes.put(selection, team != null ? "TEAM:" + team : "ORG:" + org);
        }
        var eligible = eligibility.isBeneficiaryEligibleBatch(subjects.values().stream().distinct().toList());
        if (subjects.values().stream().anyMatch(subject -> !Boolean.TRUE.equals(eligible.get(subject)))) {
            throw new BusinessException(com.mannschaft.app.payment.PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND);
        }
        return scopes;
    }
}
