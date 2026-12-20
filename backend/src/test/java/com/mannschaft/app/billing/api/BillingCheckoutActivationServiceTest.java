package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.BillingContractEntity;
import com.mannschaft.app.billing.BillingContractRepository;
import com.mannschaft.app.billing.BillingContractService;
import com.mannschaft.app.billing.ContractStatus;
import com.mannschaft.app.billing.EntitlementScopeKind;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BillingCheckoutActivationServiceTest {
    @Test void 正の初回入金投影とScheduleの両方が揃った時だけ契約を有効にする() {
        var invoices = mock(BillingInvoiceJpaRepository.class); var contracts = mock(BillingContractRepository.class);
        var billing = mock(BillingContractService.class);
        var service = new BillingCheckoutActivationService(invoices, contracts, billing,
                Clock.fixed(Instant.parse("2026-12-20T00:00:00Z"), ZoneOffset.UTC));
        UUID id = UUID.randomUUID(), customer = UUID.randomUUID();
        var a = BillingCheckoutAttemptEntity.builder().contractId(id).stripeCustomerRef("cus_fixed").stripeInitialInvoiceRef("in_fixed")
                .stripeScheduleRef("sched_fixed").stripeSessionRef("cs_fixed").stripeInitialIntentRef("pi_fixed")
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
        when(billing.activatePaidContract(eq(id), eq("cus_fixed"), isNull(), any())).thenReturn(result);
        service.activateIfReady(a);
        verify(billing).activatePaidContract(eq(id), eq("cus_fixed"), isNull(), any());
        assertThat(a.getStatus()).isEqualTo(BillingCheckoutAttemptStatus.ACTIVE);
        service.activateIfReady(a); verify(billing, times(1)).activatePaidContract(any(), any(), any(), any());
        var zero = BillingCheckoutAttemptEntity.builder().contractId(UUID.randomUUID()).initialAmount(0L)
                .status(BillingCheckoutAttemptStatus.SCHEDULED).build();
        service.activateIfReady(zero); verify(billing, times(1)).activatePaidContract(any(), any(), any(), any());
    }
}
