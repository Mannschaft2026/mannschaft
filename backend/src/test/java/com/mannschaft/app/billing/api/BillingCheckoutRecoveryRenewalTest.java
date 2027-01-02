package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.billing.BillingContractService;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.invoice.BillingInvoiceOwner;
import com.mannschaft.app.billing.invoice.BillingInvoiceProjectionService;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.InvoiceLineView;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.InvoiceView;
import com.mannschaft.app.billing.invoice.StripeInvoiceRetriever;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class BillingCheckoutRecoveryRenewalTest {
    private static final String SIGNED = """
            {"data":{"object":{"amount_paid":3300,"paid_out_of_band":false}}}
            """;
    private final BillingCheckoutAttemptRepository attempts = mock(BillingCheckoutAttemptRepository.class);
    private final BillingContractService contracts = mock(BillingContractService.class);
    private final BillingInvoiceProjectionService projection = mock(BillingInvoiceProjectionService.class);
    private final StripeInvoiceRetriever stripe = mock(StripeInvoiceRetriever.class);
    private final BillingCheckoutRecoveryRenewal service =
            new BillingCheckoutRecoveryRenewal(attempts, contracts, new ObjectMapper(), projection, stripe);
    private final BillingInvoiceOwner owner =
            new BillingInvoiceOwner(UUID.randomUUID(), UUID.randomUUID(), EntitlementScopeKind.TEAM, 42L, null);

    @Test
    void 回収済み契約は署名済み入金とStripe正本を照合して期限を延長する() {
        markRecovered();
        var official = invoice("cus_fixed");
        when(stripe.retrieve("in_paid")).thenReturn(Optional.of(official));
        when(projection.projectApprovedCheckoutPayment(official, owner, 15L))
                .thenReturn(new BillingInvoiceProjectionService.ProjectionResult(true, null));
        when(contracts.extendRecoveredApprovedCheckout(eq(owner.contractId()), eq("sub_fixed"), any())).thenReturn(true);

        var result = service.prepare(owner, invoice("cus_fixed"), false, SIGNED).orElseThrow();
        service.apply(result, owner, 15L);

        assertThat(result.period().end()).isEqualTo(Instant.parse("2027-03-31T15:00:00Z"));
        verify(contracts).extendRecoveredApprovedCheckout(eq(owner.contractId()), eq("sub_fixed"), any());
    }

    @Test
    void 回収していない契約は従来経路へ委ねる() {
        assertThat(service.prepare(owner, invoice("cus_fixed"), false, SIGNED)).isEmpty();

        verifyNoInteractions(stripe, projection);
    }

    @Test
    void Stripe正本が別Customerなら投影しない() {
        markRecovered();
        when(stripe.retrieve("in_paid")).thenReturn(Optional.of(invoice("cus_other")));

        assertThatThrownBy(() -> service.prepare(owner, invoice("cus_fixed"), false, SIGNED))
                .isInstanceOf(StripeWebhookRetryableException.class);

        verifyNoInteractions(projection);
    }

    @Test
    void Stripe外の入金を回収済み契約の延長に使わない() {
        markRecovered();

        assertThatThrownBy(() -> service.prepare(owner, invoice("cus_fixed"), false, SIGNED.replace("false", "true")))
                .isInstanceOf(StripeWebhookRetryableException.class);

        verifyNoInteractions(stripe, projection);
    }

    private void markRecovered() {
        var snapshot = """
                {"customerId":"%s","monthly":{"taxName":"消費税","taxRateBasisPoints":1000}}
                """.formatted(owner.billingCustomerId());
        var attempt = BillingCheckoutAttemptEntity.builder().contractId(owner.contractId()).stripeCustomerRef("cus_fixed")
                .status(BillingCheckoutAttemptStatus.ACTIVE).quoteSnapshot(snapshot).stripePriceRef("price_fixed")
                .stripeLivemode(false).monthlyAmount(3300L).build();
        when(attempts.findByStripeSubscriptionRef("sub_fixed")).thenReturn(Optional.of(attempt));
        when(contracts.hasRecoveredApprovedCheckout(owner.contractId(), "sub_fixed")).thenReturn(true);
    }

    private InvoiceView invoice(String customer) {
        long from = Instant.parse("2027-02-28T15:00:00Z").getEpochSecond();
        long until = Instant.parse("2027-03-31T15:00:00Z").getEpochSecond();
        var line = new InvoiceLineView("il_1", "月額", BigDecimal.ONE, 3300L, 0L, 300L, true, false, 1000,
                "消費税", "price_fixed", from, until, true, true);
        return new InvoiceView("in_paid", customer, "sub_fixed", "paid", "subscription_cycle", "jpy", 3300L, 0L,
                300L, 3300L, from, until, null, null, null, List.of(line), true);
    }
}
