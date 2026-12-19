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
        verify(eligibility, times(1)).requireBeneficiaryEligible(2L,4L,null);
        verify(eligibility, times(1)).requireBeneficiaryEligible(1L,4L,null);
    }
    @Test void reevaluatesRevokedGuardianAndMembershipOnEachCall() {
        when(parents.listApprovedChildUserIds(1L)).thenReturn(List.of(2L), List.of());
        when(items.findByIdOrThrow(10L)).thenReturn(PaymentItemEntity.builder().organizationId(7L).build());
        gate.require(List.of(line(2,10)), 1L);
        assertThrows(BusinessException.class, () -> gate.require(List.of(line(2,10)), 1L));
        verify(eligibility, times(1)).requireBeneficiaryEligible(2L,null,7L);
    }
    @Test void reevaluatesMembershipAndDetectsChangedScope() {
        when(items.findByIdOrThrow(10L)).thenReturn(
                PaymentItemEntity.builder().teamId(4L).build(),
                PaymentItemEntity.builder().organizationId(7L).build());
        assertEquals("TEAM:4", gate.require(List.of(line(1,10)), 1L).get(line(1,10)));
        assertEquals("ORG:7", gate.require(List.of(line(1,10)), 1L).get(line(1,10)));
        verify(eligibility).requireBeneficiaryEligible(1L,4L,null);
        verify(eligibility).requireBeneficiaryEligible(1L,null,7L);
        doThrow(mock(BusinessException.class)).when(eligibility).requireBeneficiaryEligible(1L,null,7L);
        assertThrows(BusinessException.class, () -> gate.require(List.of(line(1,10)), 1L));
    }
}
