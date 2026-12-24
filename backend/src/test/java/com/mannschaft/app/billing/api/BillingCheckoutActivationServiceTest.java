package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.BillingContractEntity;
import com.mannschaft.app.billing.BillingContractRepository;
import com.mannschaft.app.billing.BillingContractService;
import com.mannschaft.app.billing.ContractStatus;
import com.mannschaft.app.billing.EntitlementScopeKind;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BillingCheckoutActivationServiceTest {
    @ParameterizedTest
    @ValueSource(strings = {"2026-12-20T00:00:00Z", "2026-12-31T15:00:00Z", "2027-01-02T00:00:00Z"})
    void 確定したScheduleと初回入金が揃えば通知が翌月初以降でも契約を有効にする(String deliveredAt) {
        var invoices = mock(BillingInvoiceJpaRepository.class); var contracts = mock(BillingContractRepository.class);
        var billing = mock(BillingContractService.class);
        var service = new BillingCheckoutActivationService(invoices, contracts, billing,
                Clock.fixed(Instant.parse(deliveredAt), ZoneOffset.UTC));
        UUID id = UUID.randomUUID(), customer = UUID.randomUUID();
        var a = BillingCheckoutAttemptEntity.builder().contractId(id).stripeCustomerRef("cus_fixed").stripeInitialInvoiceRef("in_fixed")
                .stripeScheduleRef("sched_fixed").stripeSessionRef("cs_fixed").stripeInitialIntentRef("pi_fixed").verifiedCheckoutEventRef("evt_fixed")
                .stripePaymentMethodRef("pm_fixed").stripeLivemode(false).initialAmount(852L).currency("JPY").nextStartAt(Instant.parse("2026-12-31T15:00:00Z"))
                .status(BillingCheckoutAttemptStatus.SCHEDULED).build();
        when(invoices.findByPspInvoiceRef("in_fixed")).thenReturn(Optional.empty());
        service.activateIfReady(a); verifyNoInteractions(billing);
        var invoice = BillingInvoiceEntity.builder().billingCustomerId(customer).contractId(id).scopeKind(EntitlementScopeKind.TEAM)
                .scopeId(42L).status("PAID").paidAt(Instant.parse("2026-12-20T00:00:00Z"))
                .currency("JPY").totalAmount(852L).pspInvoiceRef("in_fixed").build();
        var contract = BillingContractEntity.builder().billingCustomerId(customer).scopeKind(EntitlementScopeKind.TEAM)
                .scopeId(42L).stripeCheckoutSessionRef("cs_fixed").status(ContractStatus.PENDING).build(); contract.setId(id);
        when(invoices.findByPspInvoiceRef("in_fixed")).thenReturn(Optional.of(invoice));
        when(contracts.findByIdForUpdate(id)).thenReturn(Optional.of(contract));
        invoice.setTotalAmount(853L);
        assertThatThrownBy(() -> service.activateIfReady(a)).isInstanceOf(RuntimeException.class);
        verifyNoInteractions(billing);
        invoice.setTotalAmount(852L);
        var result = mock(BillingContractService.ContractResult.class); when(result.status()).thenReturn(ContractStatus.ACTIVE); when(result.contractId()).thenReturn(id);
        when(billing.activateApprovedCheckout(eq(id), eq("cus_fixed"), any())).thenReturn(result);
        service.activateIfReady(a);
        verify(billing).activateApprovedCheckout(eq(id), eq("cus_fixed"), eq(java.time.LocalDateTime.of(2027, 1, 1, 0, 0)));
        assertThat(a.getStatus()).isEqualTo(BillingCheckoutAttemptStatus.ACTIVE);
        service.activateIfReady(a); verify(billing, times(1)).activateApprovedCheckout(any(), any(), any());
        var zero = BillingCheckoutAttemptEntity.builder().contractId(UUID.randomUUID()).initialAmount(0L)
                .status(BillingCheckoutAttemptStatus.SCHEDULED).build();
        service.activateIfReady(zero); verify(billing, times(1)).activateApprovedCheckout(any(), any(), any());
    }

    @Test void 初回0円はカード登録とScheduleが確認された後に期限付き権利を発行する() {
        var invoices = mock(BillingInvoiceJpaRepository.class); var contracts = mock(BillingContractRepository.class);
        var billing = mock(BillingContractService.class);
        var service = new BillingCheckoutActivationService(invoices, contracts, billing,
                Clock.fixed(Instant.parse("2026-12-20T00:00:00Z"), ZoneOffset.UTC));
        UUID id = UUID.randomUUID();
        var a = BillingCheckoutAttemptEntity.builder().contractId(id).stripeCustomerRef("cus_fixed")
                .stripeScheduleRef("sched_fixed").stripeSessionRef("cs_fixed").stripeInitialIntentRef("seti_fixed")
                .stripePaymentMethodRef("pm_fixed").stripeLivemode(false).initialAmount(0L).currency("JPY")
                .nextStartAt(Instant.parse("2026-12-31T15:00:00Z"))
                .status(BillingCheckoutAttemptStatus.SCHEDULED).build();
        var contract = BillingContractEntity.builder().stripeCheckoutSessionRef("cs_fixed").status(ContractStatus.PENDING).build();
        contract.setId(id); when(contracts.findByIdForUpdate(id)).thenReturn(Optional.of(contract));
        assertThatThrownBy(() -> service.activateIfReady(a)).isInstanceOf(RuntimeException.class);
        verifyNoInteractions(billing);
        var verified = BillingCheckoutAttemptEntity.builder().contractId(id).stripeCustomerRef("cus_fixed")
                .stripeScheduleRef("sched_fixed").stripeSessionRef("cs_fixed").stripeInitialIntentRef("seti_fixed")
                .stripePaymentMethodRef("pm_fixed").stripeLivemode(false).initialAmount(0L).currency("JPY")
                .nextStartAt(Instant.parse("2026-12-31T15:00:00Z")).verifiedCheckoutEventRef("evt_fixed")
                .status(BillingCheckoutAttemptStatus.SCHEDULED).build();
        var result = mock(BillingContractService.ContractResult.class);
        when(result.status()).thenReturn(ContractStatus.ACTIVE); when(result.contractId()).thenReturn(id);
        when(billing.activateApprovedCheckout(eq(id), eq("cus_fixed"), any())).thenReturn(result);
        service.activateIfReady(verified);
        verify(billing).activateApprovedCheckout(id, "cus_fixed", java.time.LocalDateTime.of(2027, 1, 1, 0, 0));
        verifyNoInteractions(invoices);
        assertThat(verified.getStatus()).isEqualTo(BillingCheckoutAttemptStatus.ACTIVE);
    }
    @ParameterizedTest
    @ValueSource(strings = {"complete", "missing_setup", "wrong_card", "phase_ended", "ordinary"})
    void 月初を越えた初回0円は同じ署名済みsetupと稼働中phaseの回収だけを受理する(String condition) {
        var invoices = mock(BillingInvoiceJpaRepository.class);
        var contracts = mock(BillingContractRepository.class);
        var billing = mock(BillingContractService.class);
        var start = Instant.parse("2026-12-31T15:00:00Z");
        var end = Instant.parse("2027-01-31T15:00:00Z");
        var now = "phase_ended".equals(condition) ? end : start.plusSeconds(60);
        var service = new BillingCheckoutActivationService(invoices, contracts, billing, Clock.fixed(now, ZoneOffset.UTC));
        UUID attemptId = UUID.randomUUID();
        UUID contractId = UUID.randomUUID();
        var a = BillingCheckoutAttemptEntity.builder().contractId(contractId).stripeCustomerRef("cus_fixed")
                .stripeScheduleRef("sched_fixed").stripeSessionRef("cs_fixed").stripeInitialIntentRef("seti_fixed")
                .stripePaymentMethodRef("pm_fixed").stripeLivemode(false).initialAmount(0L).monthlyAmount(3300L)
                .stripePriceRef("price_fixed").currency("JPY").nextStartAt(start)
                .verifiedCheckoutEventRef("missing_setup".equals(condition) ? null : "evt_setup")
                .status(BillingCheckoutAttemptStatus.SCHEDULED).build();
        a.setId(attemptId);
        var contract = BillingContractEntity.builder().stripeCheckoutSessionRef("cs_fixed").status(ContractStatus.PENDING).build();
        contract.setId(contractId);
        when(contracts.findByIdForUpdate(contractId)).thenReturn(Optional.of(contract));
        var evidence = new BillingCheckoutSubscriptionBindingService.Evidence("sub_fixed", "sched_fixed", "cus_fixed",
                "wrong_card".equals(condition) ? "pm_other" : "pm_fixed", "cus_fixed", "price_fixed", "jpy", 3300,
                "month", 1, "txr_fixed", start, end, false, Map.of(
                    "billingCheckoutAttemptId", attemptId.toString(), "billingContractId", contractId.toString(),
                    "stripeTaxRate", "txr_fixed"));

        if ("complete".equals(condition)) {
            var result = mock(BillingContractService.ContractResult.class);
            when(result.status()).thenReturn(ContractStatus.ACTIVE);
            when(result.contractId()).thenReturn(contractId);
            when(billing.activateApprovedCheckout(contractId, "cus_fixed", LocalDateTime.of(2027, 1, 1, 0, 0)))
                    .thenReturn(result);
            service.activateRecoveredFirstPhase(a, evidence);
            verify(billing).activateApprovedCheckout(contractId, "cus_fixed", LocalDateTime.of(2027, 1, 1, 0, 0));
            assertThat(a.getStatus()).isEqualTo(BillingCheckoutAttemptStatus.ACTIVE);
        } else {
            assertThatThrownBy(() -> {
                if ("ordinary".equals(condition)) service.activateIfReady(a);
                else service.activateRecoveredFirstPhase(a, evidence);
            }).isInstanceOf(com.mannschaft.app.payment.service.StripeWebhookRetryableException.class);
            verifyNoInteractions(billing);
            assertThat(a.getStatus()).isEqualTo(BillingCheckoutAttemptStatus.SCHEDULED);
        }
        verifyNoInteractions(invoices);
    }

}
