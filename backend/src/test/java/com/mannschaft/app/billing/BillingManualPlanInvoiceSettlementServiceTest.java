package com.mannschaft.app.billing;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class BillingManualPlanInvoiceSettlementServiceTest {
    private final Instant now = Instant.parse("2026-12-19T03:00:00Z");
    private final UUID operation = UUID.randomUUID();
    private final UUID contractId = UUID.randomUUID();
    private final UUID oldBand = UUID.randomUUID();
    private final UUID newBand = UUID.randomUUID();
    private final String operationRef = operation.toString();
    private final String switchKey = "billing-plan-switch:" + operation;
    private final String refundKey = "plan-invoice:" + operation + ":refund";
    private final String hash = "a".repeat(64);
    private final BillingManualPlanInvoiceSettlementService.PaidInvoice invoice =
            new BillingManualPlanInvoiceSettlementService.PaidInvoice(operation, "in_test", "pi_test", hash);
    private final StripePaymentProvider.PaidPlanSwitchTerms terms = new StripePaymentProvider.PaidPlanSwitchTerms(
            operationRef, "sub_test", "cus_test", "price_old", "price_new", 1L, 10L, 20L, switchKey);
    private final BillingContractOperationSagaService operations = mock(BillingContractOperationSagaService.class);
    private final BillingContractChangeRepository changes = mock(BillingContractChangeRepository.class);
    private final BillingContractRepository contracts = mock(BillingContractRepository.class);
    private final BillingPriceBandVersionRepository prices = mock(BillingPriceBandVersionRepository.class);
    private final BillingPlanChangeConfirmationService confirmation = mock(BillingPlanChangeConfirmationService.class);
    private final BillingPlanCompensationStore store = mock(BillingPlanCompensationStore.class);
    private final StripePaymentProvider provider = mock(StripePaymentProvider.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final BillingManualPlanInvoiceSettlementService service = new BillingManualPlanInvoiceSettlementService(
            operations, changes, contracts, prices, confirmation, store, provider, transactions, events,
            Clock.fixed(now, ZoneOffset.UTC));
    private BillingContractChangeEntity change;

    @BeforeEach
    void setUp() {
        when(operations.isManualPlanInvoice(operation)).thenReturn(true);
        when(store.readReservation(operationRef)).thenReturn(new BillingPlanCompensationStore.Reservation(
                operationRef, UUID.randomUUID().toString(), contractId.toString(), "cus_test", "sub_test", "pm_test",
                1100, "JPY", hash));
        when(store.findOwnedInvoice("in_test", "cus_test", "pi_test"))
                .thenReturn(Optional.of(new BillingPlanCompensationStore.OwnedInvoice(operation, "PAID")));
        when(store.read(operationRef)).thenReturn(new BillingPlanCompensationStore.Snapshot("PAID", "evt_invoice_paid",
                null, null, null));
        change = BillingContractChangeEntity.builder().contractId(contractId).stripeSubscriptionRef("sub_test")
                .fromPriceBandVersionId(oldBand).toPriceBandVersionId(newBand).organizationId(76L).createdBy(42L).build();
        when(changes.findByOperationIdAndDeletedAtIsNull(operation)).thenReturn(Optional.of(change));
        when(contracts.findByIdAndDeletedAtIsNull(contractId)).thenReturn(Optional.of(
                BillingContractEntity.builder().pspCustomerRef("cus_test").pspSubscriptionRef("sub_test").build()));
        when(prices.findByIdAndDeletedAtIsNull(oldBand)).thenReturn(Optional.of(
                BillingPriceBandVersionEntity.builder().stripePriceRef("price_old").build()));
        when(prices.findByIdAndDeletedAtIsNull(newBand)).thenReturn(Optional.of(
                BillingPriceBandVersionEntity.builder().stripePriceRef("price_new").build()));
        when(store.startSwitch(operationRef, switchKey)).thenReturn(true);
    }

    @Test
    void 切替結果不明では契約更新も返金もしない() {
        when(provider.switchPaidPlanWithoutProration(terms, true))
                .thenReturn(StripePaymentProvider.PaidPlanSwitchOutcome.UNKNOWN);

        assertThat(service.reconcile(invoice, terms)).isEqualTo(BillingManualPlanInvoiceSettlementService.Result.AWAITING_RESULT);
        verify(store).switchUnknown(operationRef, switchKey);
        verify(store, never()).startRefund(anyString(), anyString());
        verify(provider, never()).refundManualPlanInvoice(any(), anyString());
        verifyNoInteractions(confirmation, events);
    }

    @Test
    void 陽性の切替確認後だけ既存契約を確定させる() {
        when(provider.switchPaidPlanWithoutProration(terms, true))
                .thenReturn(StripePaymentProvider.PaidPlanSwitchOutcome.SWITCHED);
        when(confirmation.confirmManualPaid(operation, "in_test", "pi_test", switchKey, store)).thenReturn(true);

        assertThat(service.reconcile(invoice, terms)).isEqualTo(BillingManualPlanInvoiceSettlementService.Result.APPLIED);
        verify(confirmation).confirmManualPaid(operation, "in_test", "pi_test", switchKey, store);
        verify(provider, never()).refundManualPlanInvoice(any(), anyString());
    }

    @Test
    void 切替前の確定不能だけを払い戻し元の契約条件を維持する() {
        when(provider.switchPaidPlanWithoutProration(terms, true))
                .thenReturn(StripePaymentProvider.PaidPlanSwitchOutcome.IMPOSSIBLE);
        when(store.switchUnknown(operationRef, switchKey)).thenReturn(true);
        when(store.switchImpossible(operationRef, switchKey)).thenReturn(true);
        when(store.startRefund(operationRef, refundKey)).thenReturn(true);
        var refundTerms = new StripePaymentProvider.ManualPlanRefundTerms(
                operationRef, "in_test", "pi_test", "cus_test", "pm_test", 1100, "JPY");
        when(provider.refundManualPlanInvoice(refundTerms, refundKey)).thenReturn(
                new StripePaymentProvider.ManualPlanInvoiceRefund("re_test", "pi_test", 1100, "jpy", "succeeded"));
        when(store.refundConfirmed(operationRef, refundKey, "re_test", "pi_test", 1100, "JPY")).thenReturn(true);
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

        assertThat(service.reconcile(invoice, terms)).isEqualTo(BillingManualPlanInvoiceSettlementService.Result.REFUNDED);
        verify(provider).refundManualPlanInvoice(refundTerms, refundKey);
        verify(confirmation).confirmFailed(change, "MANUAL_PLAN_CHANGE_FULLY_REFUNDED");
        verify(events).publishEvent(new BillingManualPlanRefundedEvent(operation, 76L, now));
        verify(confirmation, never()).confirmManualPaid(operation, "in_test", "pi_test", switchKey, store);
    }

    @Test
    void 返金送信結果不明は元のStripe記録を照合し再送せず確定する() {
        when(store.read(operationRef)).thenReturn(new BillingPlanCompensationStore.Snapshot(
                "REFUND_CALLING", "evt_invoice_paid", switchKey, refundKey, null));
        var refundTerms = new StripePaymentProvider.ManualPlanRefundTerms(
                operationRef, "in_test", "pi_test", "cus_test", "pm_test", 1100, "JPY");
        when(provider.findManualPlanInvoiceRefund(refundTerms)).thenReturn(Optional.empty(), Optional.of(
                new StripePaymentProvider.ManualPlanInvoiceRefund("re_test", "pi_test", 1100, "jpy", "succeeded")));
        when(store.refundConfirmed(operationRef, refundKey, "re_test", "pi_test", 1100, "JPY")).thenReturn(true);
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

        assertThat(service.reconcile(invoice, terms)).isEqualTo(BillingManualPlanInvoiceSettlementService.Result.AWAITING_RESULT);
        verifyNoInteractions(confirmation, events);
        assertThat(service.reconcile(invoice, terms)).isEqualTo(BillingManualPlanInvoiceSettlementService.Result.REFUNDED);
        verify(provider, never()).refundManualPlanInvoice(any(), anyString());
        verify(provider, never()).switchPaidPlanWithoutProration(terms, true);
        verify(confirmation).confirmFailed(change, "MANUAL_PLAN_CHANGE_FULLY_REFUNDED");
        verify(events).publishEvent(new BillingManualPlanRefundedEvent(operation, 76L, now));
    }

    @Test
    void 署名入金を保存していない試行ではStripeに接続しない() {
        when(store.read(operationRef)).thenReturn(new BillingPlanCompensationStore.Snapshot("PAY_CALLING", null, null, null, null));

        assertThatThrownBy(() -> service.reconcile(invoice, terms)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(provider, confirmation);
    }
}
