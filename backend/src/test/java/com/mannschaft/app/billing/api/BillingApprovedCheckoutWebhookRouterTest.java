package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class BillingApprovedCheckoutWebhookRouterTest {
    private final BillingApprovedCheckoutWebhookDispatcher checkout = mock(BillingApprovedCheckoutWebhookDispatcher.class);
    private final BillingCheckoutInitialInvoiceDispatcher initial = mock(BillingCheckoutInitialInvoiceDispatcher.class);
    private final BillingCheckoutSubscriptionWebhookDispatcher subscription = mock(BillingCheckoutSubscriptionWebhookDispatcher.class);
    private final BillingCheckoutFirstRenewalInvoiceDispatcher renewal = mock(BillingCheckoutFirstRenewalInvoiceDispatcher.class);
    private final BillingApprovedCheckoutWebhookRouter router =
            new BillingApprovedCheckoutWebhookRouter(checkout, initial, subscription, renewal, new ObjectMapper());

    @Test
    void 初回入金が先着して再送が必要な場合は継続請求へ流さない() {
        String payload = invoiceWith("\"metadata\":{\"billingCheckoutAttemptId\":\"attempt\"}");
        var retry = new StripeWebhookRetryableException("初回を再送");
        when(initial.handle(payload, "signature")).thenThrow(retry);

        assertThatThrownBy(() -> router.handle("invoice.paid", payload, "signature")).isSameAs(retry);
        verifyNoInteractions(renewal, checkout, subscription);
    }

    @Test
    void マーカーなしの署名済みBasil請求は専用処理やStripeの追加照会を行わない() {
        String payload = invoiceWith("\"parent\":{\"type\":\"subscription_details\",\"subscription_details\":{\"metadata\":{}}}");

        assertThat(router.handle("invoice.paid", payload, "signature")).isFalse();

        verifyNoInteractions(initial, renewal, checkout, subscription);
    }

    @Test
    void マーカー付きBasil継続請求だけを専用照合へ渡す() {
        String payload = invoiceWith("""
                "parent":{"type":"subscription_details","subscription_details":{"metadata":{"billingCheckoutAttemptId":"attempt"}}}
                """);
        when(renewal.handle(payload, "signature")).thenReturn(true);

        assertThat(router.handle("invoice.paid", payload, "signature")).isTrue();

        verify(renewal).handle(payload, "signature");
        verifyNoInteractions(initial, checkout, subscription);
    }

    @Test
    void 現行期間の署名で回収した後は従来の入金投影へ渡す() {
        String payload = invoiceWith("\"subscription_details\":{\"metadata\":{\"billingCheckoutAttemptId\":\"attempt\"}}")
                .replace("subscription_create", "subscription_cycle");
        when(renewal.handle(payload, "signature")).thenReturn(true);

        assertThat(router.handle("invoice.paid", payload, "signature")).isFalse();
        verify(renewal).handle(payload, "signature");
        verifyNoInteractions(initial, checkout, subscription);
    }

    @Test
    void 所有マーカーがあってもイベント種別が一致しなければ照合を開始しない() {
        String payload = invoiceWith("\"metadata\":{\"billingCheckoutAttemptId\":\"attempt\"}")
                .replace("invoice.paid", "invoice.updated");

        assertThatThrownBy(() -> router.handle("invoice.paid", payload, "signature"))
                .isInstanceOf(StripeWebhookRetryableException.class);
        verifyNoInteractions(initial, renewal, checkout, subscription);
    }

    private String invoiceWith(String fields) {
        return """
                {"id":"evt_renewal","type":"invoice.paid","livemode":false,"data":{"object":{
                  "object":"invoice","billing_reason":"subscription_create",%s
                }}}
                """.formatted(fields);
    }
}
