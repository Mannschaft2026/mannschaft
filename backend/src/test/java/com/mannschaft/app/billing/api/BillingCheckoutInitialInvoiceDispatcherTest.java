package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.billing.invoice.StripeBillingPayloadParser;
import com.mannschaft.app.billing.invoice.StripeInvoiceRetriever;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class BillingCheckoutInitialInvoiceDispatcherTest {
    private final StripePaymentProvider stripe = mock(StripePaymentProvider.class);
    private final StripeInvoiceRetriever invoices = mock(StripeInvoiceRetriever.class);
    private final BillingCheckoutInitialInvoiceTransactionService transaction =
            mock(BillingCheckoutInitialInvoiceTransactionService.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final BillingCheckoutInitialInvoiceDispatcher dispatcher = new BillingCheckoutInitialInvoiceDispatcher(
            stripe, new StripeBillingPayloadParser(mapper), invoices, transaction, mapper);

    @ParameterizedTest
    @ValueSource(strings = {"invoice.updated", "invoice.payment_succeeded", "invoice.finalized"})
    void 初回請求の付随イベントは請求や権利を変更せず受理する(String type) {
        String payload = payload(type, "in_initial");
        signed(payload, type);

        assertThat(dispatcher.handle(payload, "sig")).isTrue();

        verifyNoInteractions(invoices, transaction);
    }

    @Test
    void 不正な署名の付随イベントは受理しない() {
        String payload = payload("invoice.updated", "in_initial");
        var invalidSignature = new IllegalArgumentException("signature");
        when(stripe.constructEvent(payload, "sig")).thenThrow(invalidSignature);

        assertThatThrownBy(() -> dispatcher.handle(payload, "sig")).isSameAs(invalidSignature);
        verifyNoInteractions(invoices, transaction);
    }

    @Test
    void 対象の支払済み通知は請求IDが無ければ再送にする() {
        String payload = payload("invoice.paid", "");
        signed(payload, "invoice.paid");

        assertThatThrownBy(() -> dispatcher.handle(payload, "sig"))
                .isInstanceOf(StripeWebhookRetryableException.class);
        verifyNoInteractions(invoices, transaction);
    }

    private void signed(String payload, String type) {
        var event = mock(StripePaymentProvider.WebhookEventInfo.class);
        when(event.type()).thenReturn(type);
        when(stripe.constructEvent(payload, "sig")).thenReturn(event);
    }

    private String payload(String type, String id) {
        return """
                {"id":"evt_initial", "type":"%s", "livemode":false, "created":1798761600,
                 "data":{"object":{"object":"invoice","id":"%s","metadata":{
                     "billingCheckoutAttemptId":"3b7ea8dc-bc6d-4aac-a664-9c1cefc68101"}}}}
                """.formatted(type, id);
    }
}
