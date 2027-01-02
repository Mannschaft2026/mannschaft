package com.mannschaft.app.payment.stripe;

import com.mannschaft.app.billing.invoice.StripeWebhookPayloadFixture;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.connect.ConnectPaymentErrorCode;
import com.mannschaft.app.payment.PaymentErrorCode;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import com.stripe.exception.ApiConnectionException;
import com.stripe.model.Invoice;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mockStatic;

class StripeApprovedCheckoutWebhookReadTest {
    private static final String SECRET = "whsec_checkout_fixture";
    private static final String INVOICE_ID = "in_approved_fixture";
    private static final String MARKER = "\"billingCheckoutAttemptId\":\"3b7ea8dc-bc6d-4aac-a664-9c1cefc68101\"";
    private final StripePaymentProviderImpl provider = new StripePaymentProviderImpl();

    StripeApprovedCheckoutWebhookReadTest() {
        ReflectionTestUtils.setField(provider, "webhookSecret", SECRET);
    }

    @ParameterizedTest
    @CsvSource({"subscription_create, false", "subscription_create, true",
            "subscription_cycle, false", "subscription_cycle, true"})
    void 署名済み専用Basil請求を再取得できない場合は再送要求にする(String billingReason, boolean billingDecoder) {
        String payload = event("invoice.paid", billingReason, MARKER);
        String signature = StripeWebhookPayloadFixture.signature(payload, SECRET);
        var failedLookup = new ApiConnectionException("synthetic lookup failure");
        try (var stripe = mockStatic(Invoice.class)) {
            stripe.when(() -> Invoice.retrieve(INVOICE_ID)).thenThrow(failedLookup);

            assertThatThrownBy(() -> {
                if (billingDecoder) {
                    provider.constructBillingSubscriptionEvent(payload, signature);
                } else {
                    provider.constructEvent(payload, signature);
                }
            }).isInstanceOf(StripeWebhookRetryableException.class).hasRootCause(failedLookup);

            stripe.verify(() -> Invoice.retrieve(INVOICE_ID));
        }
    }

    @Test
    void 署名不正の所有マーカーを信頼せずStripeを照会しない() {
        String payload = event("invoice.paid", "subscription_create", MARKER);
        String signature = StripeWebhookPayloadFixture.signature(payload, "whsec_invalid_fixture");
        try (var stripe = mockStatic(Invoice.class)) {
            assertThatThrownBy(() -> provider.constructEvent(payload, signature))
                    .isInstanceOfSatisfying(BusinessException.class,
                            error -> assertThat(error.getErrorCode()).isEqualTo(PaymentErrorCode.WEBHOOK_SIGNATURE_INVALID));
            stripe.verifyNoInteractions();
        }
    }

    @Test
    void 非所有の通常継続Basil請求は従来の再取得とエラー契約を使う() {
        String payload = event("invoice.paid", "subscription_cycle", "");
        String signature = StripeWebhookPayloadFixture.signature(payload, SECRET);
        var failedLookup = new ApiConnectionException("synthetic lookup failure");
        try (var stripe = mockStatic(Invoice.class)) {
            stripe.when(() -> Invoice.retrieve(INVOICE_ID)).thenThrow(failedLookup);

            assertThatThrownBy(() -> provider.constructEvent(payload, signature))
                    .isInstanceOfSatisfying(BusinessException.class,
                            error -> assertThat(error.getErrorCode()).isEqualTo(ConnectPaymentErrorCode.STRIPE_API_ERROR))
                    .hasRootCause(failedLookup);

            stripe.verify(() -> Invoice.retrieve(INVOICE_ID));
        }
    }

    private String event(String type, String reason, String subscriptionMetadata) {
        return """
                {"id":"evt_checkout_fixture","object":"event","api_version":"2025-07-30.basil",
                 "type":"%s","livemode":false,"created":1798761600,"data":{"object":{
                   "id":"%s","object":"invoice","billing_reason":"%s",
                   "parent":{"type":"subscription_details","subscription_details":{
                     "subscription":"sub_fixture","metadata":{%s}}}
                 }}}
                """.formatted(type, INVOICE_ID, reason, subscriptionMetadata);
    }
}
