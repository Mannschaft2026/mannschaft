package com.mannschaft.app.billing.api;

import com.stripe.model.checkout.Session;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BillingCheckoutApprovedFlowTest {
    @Test void Session正本を照合して保存後にだけURLを返す() throws Exception {
        var tx = mock(BillingCheckoutActorOperations.class);
        var urls = mock(BillingCheckoutReturnUrlService.class);
        var gateway = mock(BillingApprovedCheckoutStripeGateway.class);
        var clock = Clock.fixed(Instant.parse("2026-12-20T00:00:00Z"), ZoneOffset.UTC);
        var service = new BillingCheckoutApprovedFlow(tx, urls, gateway, clock);
        UUID attempt = UUID.randomUUID(), contract = UUID.randomUUID(), quote = UUID.randomUUID(), approval = UUID.randomUUID(), customer = UUID.randomUUID();
        var d = new BillingCheckoutAttemptTransactionService.Dispatch(attempt, contract, quote, approval, customer,
                "TEAM", 42L, "cus_fixed", "price_fixed", "txr_fixed", "消費税", 1000, 852, 3300, "JPY",
                Instant.parse("2026-12-31T15:00:00Z"), Instant.parse("2026-12-20T02:00:00Z"), "プラン", null);
        when(tx.reserve(5L, "session", quote, approval, approval.toString()))
                .thenReturn(new BillingCheckoutAttemptTransactionService.Reservation(attempt, contract, BillingCheckoutAttemptStatus.RESERVED, false));
        when(tx.dispatch(attempt, 5L, "session", approval)).thenReturn(d);
        when(urls.urls(d, 5L, "session")).thenReturn(new BillingCheckoutReturnUrlService.Urls("https://example.test/s", "https://example.test/c"));
        var created = mock(Session.class); var actual = mock(Session.class);
        when(created.getId()).thenReturn("cs_fixed"); when(gateway.createCheckout(any())).thenReturn(created);
        when(gateway.retrieveCheckout("cs_fixed")).thenReturn(actual);
        when(actual.getId()).thenReturn("cs_fixed"); when(actual.getStatus()).thenReturn("open");
        when(actual.getMode()).thenReturn("payment"); when(actual.getCustomer()).thenReturn("cus_fixed");
        when(actual.getAmountTotal()).thenReturn(852L); when(actual.getCurrency()).thenReturn("jpy");
        when(actual.getExpiresAt()).thenReturn(d.expiresAt().getEpochSecond()); when(actual.getUrl()).thenReturn("https://checkout.stripe.com/c/pay/cs_fixed");
        when(actual.getSuccessUrl()).thenReturn("https://example.test/s"); when(actual.getCancelUrl()).thenReturn("https://example.test/c");
        var metadata = Map.ofEntries(Map.entry("billingCheckoutAttemptId", attempt.toString()), Map.entry("billingContractId", contract.toString()),
                Map.entry("billingQuoteId", quote.toString()), Map.entry("billingApprovalId", approval.toString()), Map.entry("scopeKind", "TEAM"), Map.entry("scopeId", "42"),
                Map.entry("initialAmount", "852"), Map.entry("monthlyAmount", "3300"), Map.entry("nextStart", Long.toString(d.nextStart().getEpochSecond())),
                Map.entry("stripePrice", "price_fixed"), Map.entry("stripeTaxRate", "txr_fixed"), Map.entry("taxBasisPoints", "1000"), Map.entry("taxName", "消費税"));
        when(actual.getMetadata()).thenReturn(metadata);
        var response = service.create(5L, "session", quote, approval, approval.toString());
        assertThat(response.checkoutUrl()).isEqualTo("https://checkout.stripe.com/c/pay/cs_fixed");
        verify(tx).attachCheckout(attempt, "cs_fixed", 5L, "session", approval);
        when(actual.getCurrency()).thenReturn(null);
        assertThatThrownBy(() -> service.create(5L, "session", quote, approval, approval.toString())).isInstanceOf(RuntimeException.class);
        when(actual.getCurrency()).thenReturn("jpy");
        when(actual.getAmountTotal()).thenReturn(853L);
        assertThatThrownBy(() -> service.create(5L, "session", quote, approval, approval.toString())).isInstanceOf(RuntimeException.class);
        verify(tx, times(1)).attachCheckout(any(), anyString(), anyLong(), anyString(), any());
        when(actual.getAmountTotal()).thenReturn(852L);
        when(actual.getMetadata()).thenReturn(Map.of());
        assertThatThrownBy(() -> service.create(5L, "session", quote, approval, approval.toString())).isInstanceOf(RuntimeException.class);
        verify(tx, times(1)).attachCheckout(any(), anyString(), anyLong(), anyString(), any());
        when(actual.getMetadata()).thenReturn(metadata);
        doThrow(new IllegalStateException("DB unavailable")).when(tx).attachCheckout(attempt, "cs_fixed", 5L, "session", approval);
        assertThatThrownBy(() -> service.create(5L, "session", quote, approval, approval.toString())).isInstanceOf(IllegalStateException.class);
    }

    @Test void 初回0円のsetupでは通貨未設定を許可し異なる通貨を拒否する() throws Exception {
        var tx = mock(BillingCheckoutActorOperations.class);
        var urls = mock(BillingCheckoutReturnUrlService.class);
        var gateway = mock(BillingApprovedCheckoutStripeGateway.class);
        var service = new BillingCheckoutApprovedFlow(tx, urls, gateway,
                Clock.fixed(Instant.parse("2026-12-20T00:00:00Z"), ZoneOffset.UTC));
        UUID attempt = UUID.randomUUID(), contract = UUID.randomUUID(), quote = UUID.randomUUID();
        UUID approval = UUID.randomUUID(), customer = UUID.randomUUID();
        var dispatch = new BillingCheckoutAttemptTransactionService.Dispatch(attempt, contract, quote, approval, customer,
                "TEAM", 42L, "cus_fixed", "price_fixed", "txr_fixed", "消費税", 1000, 0, 3300, "JPY",
                Instant.parse("2026-12-31T15:00:00Z"), Instant.parse("2026-12-20T02:00:00Z"), "プラン", null);
        when(tx.reserve(5L, "session", quote, approval, approval.toString()))
                .thenReturn(new BillingCheckoutAttemptTransactionService.Reservation(attempt, contract, BillingCheckoutAttemptStatus.RESERVED, false));
        when(tx.dispatch(attempt, 5L, "session", approval)).thenReturn(dispatch);
        when(urls.urls(dispatch, 5L, "session")).thenReturn(new BillingCheckoutReturnUrlService.Urls("https://example.test/s", "https://example.test/c"));
        var created = mock(Session.class);
        var actual = mock(Session.class);
        when(created.getId()).thenReturn("cs_zero");
        when(gateway.createCheckout(any())).thenReturn(created);
        when(gateway.retrieveCheckout("cs_zero")).thenReturn(actual);
        when(actual.getId()).thenReturn("cs_zero");
        when(actual.getStatus()).thenReturn("open");
        when(actual.getMode()).thenReturn("setup");
        when(actual.getCustomer()).thenReturn("cus_fixed");
        when(actual.getExpiresAt()).thenReturn(dispatch.expiresAt().getEpochSecond());
        when(actual.getUrl()).thenReturn("https://checkout.stripe.com/c/pay/cs_zero");
        when(actual.getSuccessUrl()).thenReturn("https://example.test/s");
        when(actual.getCancelUrl()).thenReturn("https://example.test/c");
        when(actual.getMetadata()).thenReturn(Map.ofEntries(Map.entry("billingCheckoutAttemptId", attempt.toString()),
                Map.entry("billingContractId", contract.toString()), Map.entry("billingQuoteId", quote.toString()),
                Map.entry("billingApprovalId", approval.toString()), Map.entry("scopeKind", "TEAM"), Map.entry("scopeId", "42"),
                Map.entry("initialAmount", "0"), Map.entry("monthlyAmount", "3300"),
                Map.entry("nextStart", Long.toString(dispatch.nextStart().getEpochSecond())), Map.entry("stripePrice", "price_fixed"),
                Map.entry("stripeTaxRate", "txr_fixed"), Map.entry("taxBasisPoints", "1000"), Map.entry("taxName", "消費税")));

        assertThat(service.create(5L, "session", quote, approval, approval.toString()).checkoutUrl())
                .isEqualTo("https://checkout.stripe.com/c/pay/cs_zero");
        when(actual.getCurrency()).thenReturn("usd");
        assertThatThrownBy(() -> service.create(5L, "session", quote, approval, approval.toString()))
                .isInstanceOf(RuntimeException.class);
        verify(tx, times(1)).attachCheckout(any(), anyString(), anyLong(), anyString(), any());
    }
}
