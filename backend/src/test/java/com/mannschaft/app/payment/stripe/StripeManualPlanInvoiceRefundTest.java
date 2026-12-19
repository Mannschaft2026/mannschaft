package com.mannschaft.app.payment.stripe;

import com.mannschaft.app.common.BusinessException;
import com.stripe.model.Charge;
import com.stripe.model.PaymentIntent;
import com.stripe.model.Refund;
import com.stripe.net.RequestOptions;
import com.stripe.param.PaymentIntentRetrieveParams;
import com.stripe.param.RefundCreateParams;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

class StripeManualPlanInvoiceRefundTest {
    private static final String KEY = "plan-invoice:operation:refund";
    private final StripeManualPlanInvoiceRefund refunds = new StripeManualPlanInvoiceRefund();

    @Test
    void 一致する元カードのChargeへ全額と元の冪等キーを明示する() throws Exception {
        var payment = capturedPayment();
        var refunded = new Refund();
        refunded.setId("re_original");
        refunded.setAmount(1100L);
        refunded.setCurrency("jpy");
        refunded.setCharge("ch_approved");
        refunded.setPaymentIntent("pi_approved");
        refunded.setStatus("succeeded");
        try (var intents = mockStatic(PaymentIntent.class); var api = mockStatic(Refund.class)) {
            intents.when(() -> PaymentIntent.retrieve(eq("pi_approved"), any(PaymentIntentRetrieveParams.class), isNull()))
                    .thenReturn(payment);
            api.when(() -> Refund.create(any(RefundCreateParams.class), any(RequestOptions.class))).thenReturn(refunded);
            var result = refunds.submit(terms("pm_approved"), KEY);
            assertThat(result).isEqualTo(new StripePaymentProvider.ManualPlanInvoiceRefund(
                    "re_original", "pi_approved", 1100L, "jpy", "succeeded"));
            var request = ArgumentCaptor.forClass(RefundCreateParams.class);
            var options = ArgumentCaptor.forClass(RequestOptions.class);
            api.verify(() -> Refund.create(request.capture(), options.capture()));
            assertThat(request.getValue().getCharge()).isEqualTo("ch_approved");
            assertThat(request.getValue().getAmount()).isEqualTo(1100L);
            assertThat(options.getValue().getIdempotencyKey()).isEqualTo(KEY);
        }
    }

    @Test
    void 元カードが承認済みカードと一致しなければ返金を送らない() {
        var payment = capturedPayment();
        try (var intents = mockStatic(PaymentIntent.class); var api = mockStatic(Refund.class)) {
            intents.when(() -> PaymentIntent.retrieve(eq("pi_approved"), any(PaymentIntentRetrieveParams.class), isNull()))
                    .thenReturn(payment);
            assertThatThrownBy(() -> refunds.submit(terms("pm_other"), KEY)).isInstanceOf(BusinessException.class);
            api.verifyNoInteractions();
        }
    }

    private StripePaymentProvider.ManualPlanRefundTerms terms(String paymentMethod) {
        return new StripePaymentProvider.ManualPlanRefundTerms(
                "operation", "in_test", "pi_approved", "cus_test", paymentMethod, 1100L, "JPY");
    }

    private PaymentIntent capturedPayment() {
        var intent = mock(PaymentIntent.class);
        var charge = mock(Charge.class);
        var methodDetails = mock(Charge.PaymentMethodDetails.class);
        when(intent.getId()).thenReturn("pi_approved");
        when(intent.getStatus()).thenReturn("succeeded");
        when(intent.getInvoice()).thenReturn("in_test");
        when(intent.getCustomer()).thenReturn("cus_test");
        when(intent.getPaymentMethod()).thenReturn("pm_approved");
        when(intent.getCurrency()).thenReturn("jpy");
        when(intent.getAmount()).thenReturn(1100L);
        when(intent.getAmountReceived()).thenReturn(1100L);
        when(intent.getLatestCharge()).thenReturn("ch_approved");
        when(intent.getLatestChargeObject()).thenReturn(charge);
        when(charge.getId()).thenReturn("ch_approved");
        when(charge.getPaymentIntent()).thenReturn("pi_approved");
        when(charge.getInvoice()).thenReturn("in_test");
        when(charge.getCustomer()).thenReturn("cus_test");
        when(charge.getPaymentMethod()).thenReturn("pm_approved");
        when(charge.getStatus()).thenReturn("succeeded");
        when(charge.getPaid()).thenReturn(true);
        when(charge.getCaptured()).thenReturn(true);
        when(charge.getAmount()).thenReturn(1100L);
        when(charge.getAmountCaptured()).thenReturn(1100L);
        when(charge.getCurrency()).thenReturn("jpy");
        when(charge.getPaymentMethodDetails()).thenReturn(methodDetails);
        when(methodDetails.getType()).thenReturn("card");
        when(methodDetails.getCard()).thenReturn(mock(Charge.PaymentMethodDetails.Card.class));
        return intent;
    }
}
