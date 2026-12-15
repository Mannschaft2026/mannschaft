package com.mannschaft.app.notification.credit.service;

import com.stripe.model.PaymentMethod;
import com.stripe.net.RequestOptions;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StripeSavedCardDetachGatewayTest {

    private final StripeSavedCardDetachGateway gateway = new StripeSavedCardDetachGateway();

    @Test
    void 別CustomerのカードはStripeで取り外さない() throws Exception {
        try (var stripe = mockStatic(PaymentMethod.class)) {
            var method = mock(PaymentMethod.class);
            when(method.getCustomer()).thenReturn("cus_different");
            stripe.when(() -> PaymentMethod.retrieve(eq("pm_card"), any(RequestOptions.class))).thenReturn(method);

            assertThatThrownBy(() -> gateway.detach("pm_card", "cus_org", "retry-key"))
                    .isInstanceOf(StripeSavedCardDetachGateway.CustomerMismatchException.class);
            verify(method, never()).detach(any(RequestOptions.class));
        }
    }

    @Test
    void 組織Customerに接続中の支払手段だけを取り外す() throws Exception {
        try (var stripe = mockStatic(PaymentMethod.class)) {
            var method = mock(PaymentMethod.class);
            when(method.getCustomer()).thenReturn("cus_org");
            when(method.detach(any(RequestOptions.class))).thenReturn(new PaymentMethod());
            stripe.when(() -> PaymentMethod.retrieve(eq("pm_card"), any(RequestOptions.class))).thenReturn(method);

            gateway.detach("pm_card", "cus_org", "retry-key");

            verify(method).detach(any(RequestOptions.class));
        }
    }

    @Test
    void Stripeで確認できた未接続の支払手段は取り外し済みとして扱う() throws Exception {
        try (var stripe = mockStatic(PaymentMethod.class)) {
            var method = mock(PaymentMethod.class);
            stripe.when(() -> PaymentMethod.retrieve(eq("pm_card"), any(RequestOptions.class))).thenReturn(method);

            gateway.detach("pm_card", "cus_org", "retry-key");

            verify(method, never()).detach(any(RequestOptions.class));
        }
    }
}
