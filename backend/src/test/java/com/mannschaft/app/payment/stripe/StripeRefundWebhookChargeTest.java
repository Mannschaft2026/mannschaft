package com.mannschaft.app.payment.stripe;

import com.stripe.model.Charge;
import com.stripe.model.Event;
import com.stripe.model.EventDataObjectDeserializer;
import com.stripe.net.Webhook;
import java.math.BigDecimal;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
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
}
