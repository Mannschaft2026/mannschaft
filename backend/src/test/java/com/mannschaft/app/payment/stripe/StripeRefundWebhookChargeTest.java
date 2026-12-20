package com.mannschaft.app.payment.stripe;

import com.stripe.model.Charge;
import com.stripe.model.Event;
import com.stripe.model.EventDataObjectDeserializer;
import com.stripe.model.Refund;
import com.stripe.model.RefundCollection;
import com.stripe.net.Webhook;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.MockedStatic;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/** Stripe の署名検証を通った charge.refunded の累計返金額を会費側へ渡す。 */
class StripeRefundWebhookChargeTest {
    @Test
    void 返金済みChargeのPIと実キャプチャ額と累計返金額を取り出す() throws Exception {
        var provider = new StripePaymentProviderImpl();
        ReflectionTestUtils.setField(provider, "webhookSecret", "whsec_test");
        Event event = mock(Event.class);
        var deserializer = mock(EventDataObjectDeserializer.class);
        Charge charge = new Charge();
        charge.setId("ch_test");
        charge.setPaymentIntent("pi_test");
        charge.setCurrency("jpy");
        charge.setAmountCaptured(1025L);
        charge.setAmountRefunded(1025L);
        when(event.getType()).thenReturn("charge.refunded");
        when(event.getDataObjectDeserializer()).thenReturn(deserializer);
        when(deserializer.getObject()).thenReturn(Optional.of(charge));
        try (MockedStatic<Webhook> webhooks = mockStatic(Webhook.class)) {
            webhooks.when(() -> Webhook.constructEvent("payload", "sig", "whsec_test")).thenReturn(event);
            var result = provider.constructEvent("payload", "sig");
            assertThat(result.paymentIntentId()).isEqualTo("pi_test");
            assertThat(result.refundAmount()).isEqualByComparingTo(BigDecimal.valueOf(1025L));
            assertThat(result.paymentIntentAmount()).isEqualByComparingTo(BigDecimal.valueOf(1025L));
        }
    }

    @ParameterizedTest
    @CsvSource({
            "succeeded, ch_test, pi_test, true, false, true",
            "pending, ch_test, pi_test, true, false, false",
            "succeeded, ch_other, pi_test, true, false, false",
            "succeeded, ch_test, pi_other, true, false, false",
            "succeeded, ch_test, pi_test, false, false, false",
            "succeeded, ch_test, pi_test, false, true, true",
            "pending, ch_test, pi_test, false, true, false",
            "succeeded, ch_other, pi_test, false, true, false",
            "succeeded, ch_test, pi_other, false, true, false"
    })
    void 同じ個別返金の署名済み成功スナップショットだけを認定する(
            String status, String chargeId, String paymentIntentId, boolean signed, boolean rawEvidence, boolean confirmed) throws Exception {
        var provider = spy(new StripePaymentProviderImpl());
        ReflectionTestUtils.setField(provider, "webhookSecret", "whsec_test");
        Event event = mock(Event.class);
        var deserializer = mock(EventDataObjectDeserializer.class);
        Charge charge = new Charge();
        charge.setId("ch_test");
        charge.setPaymentIntent("pi_test");
        var refund = new Refund();
        refund.setId("re_test");
        refund.setStatus(status);
        refund.setCharge(chargeId);
        refund.setPaymentIntent(paymentIntentId);
        var refunds = new RefundCollection();
        refunds.setData(List.of(refund));
        charge.setRefunds(refunds);
        when(event.getType()).thenReturn("charge.refunded");
        when(event.getDataObjectDeserializer()).thenReturn(deserializer);
        when(deserializer.getObject()).thenReturn(signed ? Optional.of(charge) : Optional.empty());
        if (!signed) {
            String rawCharge = rawEvidence ? """
                    {"object":"charge","id":"ch_test","payment_intent":"pi_test",
                     "refunds":{"data":[{"object":"refund","id":"re_test","status":"%s",
                                            "charge":"%s","payment_intent":"%s"}]}}
                    """.formatted(status, chargeId, paymentIntentId)
                    : """
                    {"object":"charge","id":"ch_test","payment_intent":"pi_test"}
                    """;
            when(deserializer.getRawJson()).thenReturn(rawCharge);
            doReturn(charge).when(provider).resolveFromRawJson(rawCharge);
        }
        try (MockedStatic<Webhook> webhooks = mockStatic(Webhook.class)) {
            webhooks.when(() -> Webhook.constructEvent("payload", "sig", "whsec_test")).thenReturn(event);
            var result = provider.constructEscrowEvent("payload", "sig");
            assertThat(result.refundId()).isEqualTo("re_test");
            assertThat(result.hasSucceededRefundSnapshot()).isEqualTo(confirmed);
        }
    }
}
