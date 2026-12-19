package com.mannschaft.app.payment.stripe;

import com.stripe.model.Charge;
import com.stripe.model.PaymentIntent;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class CapturedCardSnapshotTest {
    @Test void 単一拡張読取で同じ成功済カード支払だけを採る() {
        var pi = mock(PaymentIntent.class); var charge = mock(Charge.class);
        var details = mock(Charge.PaymentMethodDetails.class);
        when(pi.getId()).thenReturn("pi_1"); when(pi.getStatus()).thenReturn("succeeded");
        when(pi.getInvoice()).thenReturn("in_1"); when(pi.getCustomer()).thenReturn("cus_1");
        when(pi.getPaymentMethod()).thenReturn("pm_1"); when(pi.getCurrency()).thenReturn("jpy");
        when(pi.getAmount()).thenReturn(777L); when(pi.getAmountReceived()).thenReturn(777L);
        when(pi.getLatestCharge()).thenReturn("ch_1"); when(pi.getLatestChargeObject()).thenReturn(charge);
        when(charge.getId()).thenReturn("ch_1"); when(charge.getPaymentIntent()).thenReturn("pi_1");
        when(charge.getInvoice()).thenReturn("in_1"); when(charge.getCustomer()).thenReturn("cus_1");
        when(charge.getPaymentMethod()).thenReturn("pm_1"); when(charge.getStatus()).thenReturn("succeeded");
        when(charge.getPaid()).thenReturn(true); when(charge.getCaptured()).thenReturn(true);
        when(charge.getAmount()).thenReturn(777L); when(charge.getAmountCaptured()).thenReturn(777L);
        when(charge.getCurrency()).thenReturn("jpy"); when(charge.getPaymentMethodDetails()).thenReturn(details);
        when(details.getType()).thenReturn("card"); when(details.getCard()).thenReturn(mock(Charge.PaymentMethodDetails.Card.class));
        assertThat(CapturedCardSnapshot.from("pi_1", pi)).isPresent();
        when(charge.getPaymentMethod()).thenReturn("pm_other"); assertThat(CapturedCardSnapshot.from("pi_1", pi)).isEmpty();
        when(charge.getPaymentMethod()).thenReturn("pm_1"); when(charge.getPaymentIntent()).thenReturn("pi_other"); assertThat(CapturedCardSnapshot.from("pi_1", pi)).isEmpty();
        when(charge.getPaymentIntent()).thenReturn("pi_1"); when(charge.getAmountCaptured()).thenReturn(776L); assertThat(CapturedCardSnapshot.from("pi_1", pi)).isEmpty();
        when(charge.getAmountCaptured()).thenReturn(777L); when(charge.getCaptured()).thenReturn(false); assertThat(CapturedCardSnapshot.from("pi_1", pi)).isEmpty();
        when(charge.getCaptured()).thenReturn(true); when(details.getType()).thenReturn("sepa_debit"); assertThat(CapturedCardSnapshot.from("pi_1", pi)).isEmpty();
    }
}
