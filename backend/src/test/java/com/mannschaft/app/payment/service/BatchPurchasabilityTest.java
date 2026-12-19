package com.mannschaft.app.payment.service;

import com.mannschaft.app.auth.service.ParentalConsentService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.family.service.CareLinkService;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BatchPurchasabilityTest {
    private final ParentalConsentService parents = mock(ParentalConsentService.class);
    private final CareLinkService care = mock(CareLinkService.class);
    private final PaymentItemService items = mock(PaymentItemService.class);
    private final PaymentBeneficiaryEligibilityGate eligibility = mock(PaymentBeneficiaryEligibilityGate.class);
    private final BatchPurchasability gate = new BatchPurchasability(parents, care, items, eligibility);
    @org.junit.jupiter.api.BeforeEach void allowEligibleSubjects() {
        when(eligibility.isBeneficiaryEligibleBatch(anyList())).thenAnswer(call -> {
            java.util.List<PaymentBeneficiaryEligibilityGate.EligibilitySubject> subjects = call.getArgument(0);
            var result = new java.util.HashMap<PaymentBeneficiaryEligibilityGate.EligibilitySubject, Boolean>();
            subjects.forEach(subject -> result.put(subject, true));
            return result;
        });
    }
    private MemberPaymentBatchApprovalService.Selection line(long user, long item) {
        return new MemberPaymentBatchApprovalService.Selection(user, item);
    }
    @Test void evaluatesGuardianListsOnceAndEligibilityOncePerBeneficiaryScope() {
        when(parents.listApprovedChildUserIds(1L)).thenReturn(List.of(2L));
        when(items.findByIdOrThrow(10L)).thenReturn(PaymentItemEntity.builder().teamId(4L).build());
        when(items.findByIdOrThrow(11L)).thenReturn(PaymentItemEntity.builder().teamId(4L).build());
        var scopes = gate.require(List.of(line(2,10), line(2,11), line(1,10)), 1L);
        assertEquals("TEAM:4", scopes.get(line(2,10)));
        verify(parents, times(1)).listApprovedChildUserIds(1L);
        verify(care, times(1)).listActiveParentWatchedRecipientIds(1L);
        verify(eligibility, times(1)).isBeneficiaryEligibleBatch(argThat(subjects ->
                subjects.size() == 2 && subjects.contains(new PaymentBeneficiaryEligibilityGate.EligibilitySubject(2L,4L,null))
                        && subjects.contains(new PaymentBeneficiaryEligibilityGate.EligibilitySubject(1L,4L,null))));
    }
    @Test void reevaluatesRevokedGuardianAndMembershipOnEachCall() {
        when(parents.listApprovedChildUserIds(1L)).thenReturn(List.of(2L), List.of());
        when(items.findByIdOrThrow(10L)).thenReturn(PaymentItemEntity.builder().organizationId(7L).build());
        gate.require(List.of(line(2,10)), 1L);
        assertThrows(BusinessException.class, () -> gate.require(List.of(line(2,10)), 1L));
        verify(eligibility, times(1)).isBeneficiaryEligibleBatch(anyList());
    }
    @Test void reevaluatesMembershipAndDetectsChangedScope() {
        when(items.findByIdOrThrow(10L)).thenReturn(
                PaymentItemEntity.builder().teamId(4L).build(),
                PaymentItemEntity.builder().organizationId(7L).build());
        assertEquals("TEAM:4", gate.require(List.of(line(1,10)), 1L).get(line(1,10)));
        assertEquals("ORG:7", gate.require(List.of(line(1,10)), 1L).get(line(1,10)));
        verify(eligibility, times(2)).isBeneficiaryEligibleBatch(anyList());
        when(eligibility.isBeneficiaryEligibleBatch(anyList())).thenReturn(java.util.Map.of(
                new PaymentBeneficiaryEligibilityGate.EligibilitySubject(1L,null,7L), false));
        assertThrows(BusinessException.class, () -> gate.require(List.of(line(1,10)), 1L));
    }
    @Test void rejectsItemScopeChangedBetweenAuthorizationAndQuote() {
        var singles = mock(MemberPaymentApprovalService.class);
        var batchGate = mock(BatchPurchasability.class);
        var approvals = mock(com.mannschaft.app.auth.service.PaymentApprovalService.class);
        var balances = mock(com.mannschaft.app.payment.recovery.FeeRecoveryBalanceRepository.class);
        var service = new MemberPaymentBatchApprovalService(singles, batchGate, approvals,
                new com.fasterxml.jackson.databind.ObjectMapper(), balances);
        var selection = line(1,10);
        var actor = new com.mannschaft.app.auth.service.PaymentApprovalActor(1L, "session");
        when(batchGate.require(List.of(selection), 1L)).thenReturn(java.util.Map.of(selection, "TEAM:4"));
        var quoted = mock(MemberPaymentApprovalService.BatchLine.class);
        var binding = mock(com.mannschaft.app.auth.service.PaymentApprovalStore.Binding.class);
        when(quoted.binding()).thenReturn(binding);
        when(binding.scope()).thenReturn("ORG:7");
        when(singles.quoteAuthorizedBatchLine(10L,1L,actor,null)).thenReturn(quoted);
        assertThrows(BusinessException.class, () -> service.quote(List.of(selection), actor));
        verifyNoInteractions(balances);
    }
}
