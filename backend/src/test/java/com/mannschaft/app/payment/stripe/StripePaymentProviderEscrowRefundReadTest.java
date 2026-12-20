package com.mannschaft.app.payment.stripe;

import com.mannschaft.app.common.BusinessException;
import com.stripe.model.Refund;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

class StripePaymentProviderEscrowRefundReadTest {
    @Test
    void 個別IDで読み取った返金を既存のEscrow型へ変換する() throws Exception {
        var stripeRefund = mock(Refund.class);
        var metadata = Map.of("mannschaftEscrowRefundAttempt", "test-attempt");
        when(stripeRefund.getId()).thenReturn("re_original");
        when(stripeRefund.getStatus()).thenReturn("succeeded");
        when(stripeRefund.getPaymentIntent()).thenReturn("pi_original");
        when(stripeRefund.getCharge()).thenReturn("ch_original");
        when(stripeRefund.getAmount()).thenReturn(3000L);
        when(stripeRefund.getCurrency()).thenReturn("jpy");
        when(stripeRefund.getTransferReversal()).thenReturn("trr_original");
        when(stripeRefund.getMetadata()).thenReturn(metadata);
        try (var sdk = mockStatic(Refund.class)) {
            sdk.when(() -> Refund.retrieve("re_original")).thenReturn(stripeRefund);

            var found = new StripePaymentProviderImpl().retrieveEscrowRefund("re_original");

            assertThat(found).isEqualTo(new StripePaymentProvider.EscrowRefundDetails("re_original", "succeeded",
                    "pi_original", "ch_original", 3000, "jpy", "trr_original", metadata));
            sdk.verify(() -> Refund.retrieve("re_original"));
            sdk.verifyNoMoreInteractions();
        }
    }

    @Test
    void 不完全なStripe資料を成功扱いしない() throws Exception {
        var stripeRefund = mock(Refund.class);
        when(stripeRefund.getId()).thenReturn("re_original");
        when(stripeRefund.getStatus()).thenReturn("succeeded");
        when(stripeRefund.getPaymentIntent()).thenReturn("pi_original");
        try (var sdk = mockStatic(Refund.class)) {
            sdk.when(() -> Refund.retrieve("re_original")).thenReturn(stripeRefund);

            assertThatThrownBy(() -> new StripePaymentProviderImpl().retrieveEscrowRefund("re_original"))
                    .isInstanceOf(BusinessException.class);
            sdk.verify(() -> Refund.retrieve("re_original"));
            sdk.verifyNoMoreInteractions();
        }
    }
}
