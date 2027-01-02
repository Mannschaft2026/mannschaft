package com.mannschaft.app.payment.stripe;

import com.mannschaft.app.common.BusinessException;
import com.stripe.model.Charge;
import com.stripe.model.PaymentIntent;
import com.stripe.model.Refund;
import com.stripe.net.RequestOptions;
import com.stripe.param.RefundCreateParams;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mockStatic;

/** Stripe 境界で確認した Charge と返金額、再送キーをそのまま送る。 */
class StripeExplicitRefundTest {
    private final StripePaymentProviderImpl provider = new StripePaymentProviderImpl();

    @Test
    void 確定Chargeのキャプチャ額と返金済み額から残額を求める() throws Exception {
        PaymentIntent intent = new PaymentIntent();
        intent.setId("pi_test");
        intent.setStatus("succeeded");
        intent.setCurrency("jpy");
        intent.setLatestCharge("ch_test");
        Charge charge = new Charge();
        charge.setId("ch_test");
        charge.setPaymentIntent("pi_test");
        charge.setPaid(true);
        charge.setAmountCaptured(1025L);
        charge.setAmountRefunded(200L);
        charge.setCurrency("jpy");
        try (MockedStatic<PaymentIntent> intents = mockStatic(PaymentIntent.class);
             MockedStatic<Charge> charges = mockStatic(Charge.class)) {
            intents.when(() -> PaymentIntent.retrieve("pi_test")).thenReturn(intent);
            charges.when(() -> Charge.retrieve("ch_test")).thenReturn(charge);
            var snapshot = provider.retrieveRefundableCharge("pi_test");
            assertThat(snapshot.chargeId()).isEqualTo("ch_test");
            assertThat(snapshot.remainingMinor()).isEqualTo(825L);
            charge.setPaymentIntent("pi_other");
            assertThatThrownBy(() -> provider.retrieveRefundableCharge("pi_test")).isInstanceOf(BusinessException.class);
        }
    }

    @Test
    void 指定額と不変の試行キーをStripeに送る() throws Exception {
        Refund result = new Refund();
        result.setId("re_test");
        result.setStatus("pending");
        try (MockedStatic<Refund> refunds = mockStatic(Refund.class)) {
            refunds.when(() -> Refund.create(any(RefundCreateParams.class), any(RequestOptions.class)))
                    .thenAnswer(invocation -> {
                        RefundCreateParams params = invocation.getArgument(0);
                        RequestOptions options = invocation.getArgument(1);
                        assertThat(params.getPaymentIntent()).isEqualTo("pi_test");
                        assertThat(params.getReverseTransfer()).isNull();
                        assertThat(params.getRefundApplicationFee()).isNull();
                        assertThat(params.getMetadata()).isEqualTo(Map.of(
                                "memberPaymentId", "42", "refundedBy", "7", "mannschaftRefundAttemptKey", "member-refund-42"));
                        assertThat(params.getAmount()).isEqualTo(825L);
                        assertThat(options.getIdempotencyKey()).isEqualTo("member-refund-42");
                        return result;
                    });
            assertThat(provider.createExplicitRefund("pi_test", 825L, 42L, 7L, "member-refund-42"))
                    .isEqualTo(new StripePaymentProvider.ExplicitRefund("re_test", "pending"));
        }
    }
    @Test
    void 返金状態照会では元PIとChargeと試行キーを取得する() throws Exception {
        Refund refund = new Refund();
        refund.setId("re_test");
        refund.setStatus("succeeded");
        refund.setPaymentIntent("pi_test");
        refund.setCharge("ch_test");
        refund.setAmount(825L);
        refund.setCurrency("jpy");
        refund.setMetadata(java.util.Map.of("mannschaftRefundAttemptKey", "member-refund-42"));
        try (MockedStatic<Refund> refunds = mockStatic(Refund.class)) {
            refunds.when(() -> Refund.retrieve("re_test")).thenReturn(refund);
            var result = provider.retrieveExplicitRefund("re_test");
            assertThat(result.paymentIntentId()).isEqualTo("pi_test");
            assertThat(result.chargeId()).isEqualTo("ch_test");
            assertThat(result.amountMinor()).isEqualTo(825L);
            assertThat(result.attemptKey()).isEqualTo("member-refund-42");
        }
    }
}
