package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.billing.BillingContractEntity;
import com.mannschaft.app.billing.BillingContractRepository;
import com.mannschaft.app.billing.ContractStatus;
import com.mannschaft.app.billing.EntitlementScopeKind;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class BillingCheckoutSubscriptionBindingServiceTest {
    @ParameterizedTest
    @ValueSource(longs = {852, 0})
    void 保存済みScheduleと最初の期間が一致する場合だけSubscriptionを一度結ぶ(long initialAmount) {
        var attempts = mock(BillingCheckoutAttemptRepository.class); var contracts = mock(BillingContractRepository.class);
        var service = new BillingCheckoutSubscriptionBindingService(attempts, contracts, new ObjectMapper(),
                Clock.fixed(Instant.parse("2027-01-01T00:00:00Z"), ZoneOffset.UTC));
        UUID attemptId = UUID.randomUUID(), contractId = UUID.randomUUID(), quoteId = UUID.randomUUID(), approvalId = UUID.randomUUID(), customerId = UUID.randomUUID();
        Instant start = Instant.parse("2026-12-31T15:00:00Z"), end = Instant.parse("2027-01-31T15:00:00Z");
        var attempt = BillingCheckoutAttemptEntity.builder().contractId(contractId).quoteId(quoteId).approvalId(approvalId)
                .stripeSessionRef("cs_fixed").stripeCustomerRef("cus_fixed").stripeScheduleRef("sched_fixed")
                .stripeInitialInvoiceRef(initialAmount == 0 ? null : "in_fixed").stripeInitialIntentRef(initialAmount == 0 ? "seti_fixed" : "pi_fixed").verifiedCheckoutEventRef("evt_fixed")
                .stripePaymentMethodRef("pm_fixed").stripePriceRef("price_fixed").stripeLivemode(false)
                .initialAmount(initialAmount).monthlyAmount(3300L).currency("JPY").nextStartAt(start)
                .quoteSnapshot("{\"scopeKind\":\"TEAM\",\"scopeId\":42,\"customerId\":\""+customerId+"\",\"stripeTaxRate\":\"txr_fixed\",\"monthly\":{\"taxName\":\"消費税\",\"taxRateBasisPoints\":1000}}")
                .status(BillingCheckoutAttemptStatus.ACTIVE).build(); attempt.setId(attemptId);
        var contract = BillingContractEntity.builder().billingCustomerId(customerId).scopeKind(EntitlementScopeKind.TEAM).scopeId(42L)
                .stripeCheckoutSessionRef("cs_fixed").pspCustomerRef("cus_fixed").status(ContractStatus.ACTIVE)
                .currentPeriodEnd(java.time.LocalDateTime.of(2026, 12, 31, 15, 0)).build(); contract.setId(contractId);
        when(attempts.findByIdForUpdate(attemptId)).thenReturn(Optional.of(attempt)); when(contracts.findByIdForUpdate(contractId)).thenReturn(Optional.of(contract));
        var metadata = Map.ofEntries(Map.entry("billingCheckoutAttemptId", attemptId.toString()), Map.entry("billingContractId", contractId.toString()),
                Map.entry("billingQuoteId", quoteId.toString()), Map.entry("billingApprovalId", approvalId.toString()), Map.entry("scopeKind", "TEAM"),
                Map.entry("scopeId", "42"), Map.entry("initialAmount", Long.toString(initialAmount)), Map.entry("monthlyAmount", "3300"),
                Map.entry("nextStart", Long.toString(start.getEpochSecond())), Map.entry("stripePrice", "price_fixed"),
                Map.entry("stripeTaxRate", "txr_fixed"), Map.entry("taxBasisPoints", "1000"), Map.entry("taxName", "消費税"));
        var e = new BillingCheckoutSubscriptionBindingService.Evidence("sub_fixed", "sched_fixed", "cus_fixed", "pm_fixed", "cus_fixed",
                "price_fixed", "jpy", 3300L, "month", 1L, "txr_fixed", start, end, false, metadata);
        var wrongPeriod = new BillingCheckoutSubscriptionBindingService.Evidence("sub_fixed", "sched_fixed", "cus_fixed", "pm_fixed", "cus_fixed",
                "price_fixed", "jpy", 3300L, "month", 1L, "txr_fixed", start.plusSeconds(1), end, false, metadata);
        assertThatThrownBy(() -> service.bind(attemptId, wrongPeriod)).isInstanceOf(RuntimeException.class);
        var wrongOwner = new BillingCheckoutSubscriptionBindingService.Evidence("sub_fixed", "sched_fixed", "cus_fixed", "pm_fixed", "cus_other",
                "price_fixed", "jpy", 3300L, "month", 1L, "txr_fixed", start, end, false, metadata);
        assertThatThrownBy(() -> service.bind(attemptId, wrongOwner)).isInstanceOf(RuntimeException.class);
        assertThat(attempt.getStripeSubscriptionRef()).isNull(); assertThat(contract.getPspSubscriptionRef()).isNull();
        service.bind(attemptId, e); service.bind(attemptId, e);
        assertThat(attempt.getStripeSubscriptionRef()).isEqualTo("sub_fixed");
        assertThat(contract.getPspSubscriptionRef()).isEqualTo("sub_fixed");
        var wrong = new BillingCheckoutSubscriptionBindingService.Evidence("sub_other", "sched_fixed", "cus_fixed", "pm_fixed", "cus_fixed",
                "price_fixed", "jpy", 3300L, "month", 1L, "txr_fixed", start, end, false, metadata);
        assertThatThrownBy(() -> service.bind(attemptId, wrong)).isInstanceOf(RuntimeException.class);
        assertThat(contract.getPspSubscriptionRef()).isEqualTo("sub_fixed");
    }
}
