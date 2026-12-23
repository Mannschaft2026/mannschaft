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
}
