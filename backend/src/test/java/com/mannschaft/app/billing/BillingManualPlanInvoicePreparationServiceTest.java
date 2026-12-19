package com.mannschaft.app.billing;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.ManualPlanInvoiceTerms;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.PreparedManualPlanInvoice;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class BillingManualPlanInvoicePreparationServiceTest {
    private final UUID operationId = UUID.randomUUID();
    private final UUID contractId = UUID.randomUUID();
    private final UUID billingCustomerId = UUID.randomUUID();
    private final UUID approvalId = UUID.randomUUID();
    private final BillingContractOperationRepository operations = mock(BillingContractOperationRepository.class);
    private final BillingContractRepository contracts = mock(BillingContractRepository.class);
    private final ActiveBillingContractOperationPointerRepository pointers = mock(ActiveBillingContractOperationPointerRepository.class);
    private final BillingPlanCompensationStore attempts = mock(BillingPlanCompensationStore.class);
    private final StripePaymentProvider stripe = mock(StripePaymentProvider.class);
    private final BillingManualPlanInvoicePreparationService service = new BillingManualPlanInvoicePreparationService(
            operations, contracts, pointers, attempts, stripe);
    private final ManualPlanInvoiceTerms terms = new ManualPlanInvoiceTerms(operationId.toString(), contractId.toString(),
            "cus_test", "sub_current", "pm_approved", "JPY", 1100, 1000, 100, List.of());
    private final String snapshotHash = "b".repeat(64);
    private final BillingPlanCompensationStore.Reservation reservation = new BillingPlanCompensationStore.Reservation(
            operationId.toString(), approvalId.toString(), contractId.toString(), "cus_test", "sub_current",
            "pm_approved", 1100, "JPY", snapshotHash);

    @BeforeEach
    void setUp() {
        when(operations.findByIdAndDeletedAtIsNull(operationId)).thenReturn(Optional.of(operation(true)));
        var pointer = mock(ActiveBillingContractOperationPointerEntity.class);
        when(pointer.getOperationId()).thenReturn(operationId);
        when(pointers.findById(contractId)).thenReturn(Optional.of(pointer));
        var contract = BillingContractEntity.builder().status(ContractStatus.ACTIVE)
                .pspSubscriptionRef("sub_current").pspCustomerRef("cus_test").billingCustomerId(billingCustomerId).build();
        when(contracts.findByIdAndDeletedAtIsNull(contractId)).thenReturn(Optional.of(contract));
    }

    @Test
    void Stripe起票より先に予約を保存し確定参照を元の予約だけに結び付ける() {
        var invoice = new PreparedManualPlanInvoice("in_test", "pi_test");
        when(attempts.reserve(reservation)).thenReturn(BillingPlanCompensationStore.ReservationResult.CREATED);
        when(stripe.prepareManualPlanInvoice(terms)).thenReturn(invoice);
        when(attempts.bindFinalized(reservation, "in_test", "pi_test"))
                .thenReturn(BillingPlanCompensationStore.ReservationResult.CREATED);

        assertThat(service.prepare(42L, approvalId, snapshotHash, terms)).isEqualTo(invoice);
        var steps = inOrder(attempts, stripe);
        steps.verify(attempts).reserve(reservation);
        steps.verify(stripe).prepareManualPlanInvoice(terms);
        steps.verify(attempts).bindFinalized(reservation, "in_test", "pi_test");
        steps.verifyNoMoreInteractions();
    }

    @Test
    void 元の予約の再送からStripeの請求を新規に作らない() {
        when(attempts.reserve(reservation)).thenReturn(BillingPlanCompensationStore.ReservationResult.REPLAY);

        assertThatThrownBy(() -> service.prepare(42L, approvalId, snapshotHash, terms)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(stripe);
    }

    @Test
    void 契約を操作するpointerを失った場合は予約もStripe起票もしない() {
        when(pointers.findById(contractId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.prepare(42L, approvalId, snapshotHash, terms)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(attempts, stripe);
    }

    private BillingContractOperationEntity operation(boolean manual) {
        return BillingContractOperationEntity.builder()
                .kind(BillingOperationKind.PLAN_CHANGE).status(BillingOperationStatus.CALLING_STRIPE)
                .actorKind(BillingOperationActorKind.USER).createdBy(42L).contractId(contractId)
                .stripeSubscriptionRef("sub_current").billingCustomerId(billingCustomerId)
                .manualPlanInvoice(manual).build();
    }
}
