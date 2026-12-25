package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class BillingCheckoutVerifiedEvidenceTest {
    @Test void 支払済み証拠が全束縛と一致する場合のみ状態を進める() {
        var attempts = mock(BillingCheckoutAttemptRepository.class);
        var contractRows = mock(BillingCheckoutContractRepository.class);
        var clock = mock(Clock.class);
        Instant originalTime = Instant.parse("2026-12-20T00:00:00Z");
        when(clock.instant()).thenReturn(originalTime);
        var tx = new BillingCheckoutAttemptTransactionService(mock(BillingQuoteJpaRepository.class), mock(BillingQuoteRepository.class), attempts,
                mock(BillingCheckoutApprovalService.class), mock(PaymentApprovalService.class), contractRows,
                mock(BillingCheckoutAccessGuard.class), mock(BillingCheckoutCustomerRepository.class), mock(BillingCheckoutPriceRepository.class),
                new ObjectMapper(), clock,
                mock(BillingCheckoutActivationService.class), mock(BillingCheckoutSubscriptionBindingService.class));
        UUID id = UUID.randomUUID(), contract = UUID.randomUUID(), quote = UUID.randomUUID(), approval = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        Instant next = Instant.parse("2026-12-31T15:00:00Z");
        var attempt = BillingCheckoutAttemptEntity.builder().contractId(contract).quoteId(quote).approvalId(approval)
                .stripeCustomerRef("cus_fixed").stripePriceRef("price_fixed").stripeSessionRef("cs_fixed")
                .currency("JPY").initialAmount(852L).monthlyAmount(3300L).nextStartAt(next)
                .createdAt(Instant.parse("2026-12-20T00:00:00Z"))
                .quoteSnapshot("{\"quoteId\":\"" + quote + "\",\"scopeKind\":\"TEAM\",\"scopeId\":42,\"customerId\":\"" + customerId + "\",\"stripeCustomer\":\"cus_fixed\",\"stripePrice\":\"price_fixed\",\"productKey\":\"PLAN\",\"stripeTaxRate\":\"txr_fixed\",\"initial\":{\"amountIncludingTax\":852},\"monthly\":{\"amountIncludingTax\":3300,\"taxName\":\"消費税\",\"taxRateBasisPoints\":1000}}")
                .status(BillingCheckoutAttemptStatus.CHECKOUT_READY).build();
        attempt.setId(id); when(attempts.findByIdForUpdate(id)).thenReturn(Optional.of(attempt));
        var metadata = Map.ofEntries(Map.entry("billingCheckoutAttemptId", id.toString()), Map.entry("billingContractId", contract.toString()),
                Map.entry("billingQuoteId", quote.toString()), Map.entry("billingApprovalId", approval.toString()), Map.entry("scopeKind", "TEAM"),
                Map.entry("scopeId", "42"), Map.entry("initialAmount", "852"), Map.entry("monthlyAmount", "3300"),
                Map.entry("nextStart", Long.toString(next.getEpochSecond())), Map.entry("stripePrice", "price_fixed"),
                Map.entry("stripeTaxRate", "txr_fixed"), Map.entry("taxBasisPoints", "1000"), Map.entry("taxName", "消費税"));
        var bad = new BillingCheckoutAttemptTransactionService.VerifiedCheckoutEvidence("evt", false, "cs_fixed", "complete", "payment", "paid",
                "cus_fixed", "jpy", 852L, "pi_fixed", "succeeded", "cus_fixed", "off_session", "jpy", 852L,
                "in_fixed", metadata, metadata, "pm_fixed", "cus_other");
        assertThatThrownBy(() -> tx.acceptVerifiedCheckout(id, bad)).isInstanceOf(RuntimeException.class);
        assertThat(attempt.getStatus()).isEqualTo(BillingCheckoutAttemptStatus.CHECKOUT_READY);
        var missingPaidCurrency = new BillingCheckoutAttemptTransactionService.VerifiedCheckoutEvidence("evt", false, "cs_fixed", "complete", "payment", "paid",
                "cus_fixed", null, 852L, "pi_fixed", "succeeded", "cus_fixed", "off_session", "jpy", 852L,
                "in_fixed", metadata, metadata, "pm_fixed", "cus_fixed");
        assertThatThrownBy(() -> tx.acceptVerifiedCheckout(id, missingPaidCurrency)).isInstanceOf(RuntimeException.class);
        var good = new BillingCheckoutAttemptTransactionService.VerifiedCheckoutEvidence("evt", false, "cs_fixed", "complete", "payment", "paid",
                "cus_fixed", "jpy", 852L, "pi_fixed", "succeeded", "cus_fixed", "off_session", "jpy", 852L,
                "in_fixed", metadata, metadata, "pm_fixed", "cus_fixed");
        tx.acceptVerifiedCheckout(id, good); tx.acceptVerifiedCheckout(id, good);
        assertThat(attempt.getStatus()).isEqualTo(BillingCheckoutAttemptStatus.INITIAL_VERIFIED);
        assertThat(attempt.getStripePaymentMethodRef()).isEqualTo("pm_fixed");
        assertThat(attempt.getStripeInitialInvoiceRef()).isEqualTo("in_fixed");
        var schedule = tx.beginSchedule(id);
        assertThat(schedule.terms().nextStart()).isEqualTo(next);
        assertThat(attempt.getStatus()).isEqualTo(BillingCheckoutAttemptStatus.SCHEDULE_CREATING);
        assertThat(schedule.recoverOnly()).isFalse();
        assertThat(tx.beginSchedule(id).recoverOnly()).isFalse();
        assertThat(tx.beginSchedule(id).terms()).isEqualTo(schedule.terms());
        when(clock.instant()).thenReturn(originalTime.plusSeconds(23 * 3600L));
        assertThat(tx.beginSchedule(id).recoverOnly()).isTrue();
        assertThat(tx.beginSchedule(id).terms()).isEqualTo(schedule.terms());
        when(clock.instant()).thenReturn(next);
        assertThat(tx.beginSchedule(id).recoverOnly()).isTrue();
        assertThat(tx.beginSchedule(id).terms()).isEqualTo(schedule.terms());
        when(clock.instant()).thenReturn(originalTime);
        var evidence = new BillingCheckoutAttemptTransactionService.VerifiedScheduleEvidence("sched_fixed", "not_started",
                "cus_fixed", "pm_fixed", "price_fixed", true, "jpy", 3300L, "month", next, "txr_fixed", false, null, metadata);
        doThrow(new IllegalStateException("取消済み")).when(contractRows)
                .lockPendingScheduleContract(contract, "cs_fixed", customerId, "cus_fixed");
        assertThatThrownBy(() -> tx.acceptRecoveredSchedule(id, evidence, null))
                .isInstanceOf(IllegalStateException.class);
        assertThat(attempt.getStatus()).isEqualTo(BillingCheckoutAttemptStatus.SCHEDULE_CREATING);
        assertThat(attempt.getStripeScheduleRef()).isNull();
        tx.acceptVerifiedSchedule(id, evidence);
        assertThat(attempt.getStatus()).isEqualTo(BillingCheckoutAttemptStatus.SCHEDULED);
        assertThat(attempt.getStripeSubscriptionRef()).isNull();
        assertThat(tx.beginSchedule(id)).isNull();
        var zero = BillingCheckoutAttemptEntity.builder().contractId(contract).quoteId(quote).approvalId(approval)
                .stripeCustomerRef("cus_fixed").stripePriceRef("price_fixed").stripeSessionRef("cs_zero")
                .currency("JPY").initialAmount(0L).monthlyAmount(3300L).nextStartAt(next).quoteSnapshot(attempt.getQuoteSnapshot())
                .status(BillingCheckoutAttemptStatus.CHECKOUT_READY).build();
        zero.setId(id); when(attempts.findByIdForUpdate(id)).thenReturn(Optional.of(zero));
        var zeroMetadata = new java.util.HashMap<>(metadata); zeroMetadata.put("initialAmount", "0");
        var zeroEvidence = new BillingCheckoutAttemptTransactionService.VerifiedCheckoutEvidence("evt_zero", false, "cs_zero", "complete", "setup", "no_payment_required",
                "cus_fixed", null, null, "seti_fixed", "succeeded", "cus_fixed", "off_session", null, null,
                null, zeroMetadata, zeroMetadata, "pm_fixed", "cus_fixed");
        var wrongCurrency = new BillingCheckoutAttemptTransactionService.VerifiedCheckoutEvidence("evt_zero", false, "cs_zero", "complete", "setup", "no_payment_required",
                "cus_fixed", "usd", null, "seti_fixed", "succeeded", "cus_fixed", "off_session", null, null,
                null, zeroMetadata, zeroMetadata, "pm_fixed", "cus_fixed");
        assertThatThrownBy(() -> tx.acceptVerifiedCheckout(id, wrongCurrency)).isInstanceOf(RuntimeException.class);
        tx.acceptVerifiedCheckout(id, zeroEvidence);
        assertThat(zero.getStatus()).isEqualTo(BillingCheckoutAttemptStatus.INITIAL_VERIFIED);
        assertThat(zero.getStripeInitialInvoiceRef()).isNull();
    }
}
