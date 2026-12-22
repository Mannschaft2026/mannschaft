package com.mannschaft.app.billing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.stripe.StripePaymentProviderImpl;
import com.stripe.model.Invoice;
import com.stripe.model.PaymentMethod;
import com.stripe.model.Subscription;
import com.stripe.net.RequestOptions;
import com.stripe.param.SubscriptionRetrieveParams;
import com.stripe.param.SubscriptionUpdateParams;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class StripeBillingContractCardTest {
    private static final String GENERATION_KEY = "mannschaftContractCardGeneration";
    private final StripePaymentProviderImpl provider = new StripePaymentProviderImpl();

    @Test
    void sameRemoteGenerationUsesSameStripeKeyAndOnlyUpdatesTargetSubscription() throws Exception {
        var subscription = billableSubscription("pm_a", 1000);
        var updated = billableSubscription("pm_b", 1000);
        when(updated.getMetadata()).thenReturn(Map.of(GENERATION_KEY, "approved"));
        when(subscription.update(any(SubscriptionUpdateParams.class), any(RequestOptions.class))).thenReturn(updated);

        try (var subscriptions = mockStatic(Subscription.class);
             var cards = mockStatic(PaymentMethod.class)) {
            subscriptions.when(() -> Subscription.retrieve(eq("sub_target"), any(SubscriptionRetrieveParams.class),
                    any(RequestOptions.class))).thenReturn(subscription);
            var card = mock(PaymentMethod.class);
            when(card.getId()).thenReturn("pm_b");
            when(card.getCustomer()).thenReturn("cus_payer");
            when(card.getType()).thenReturn("card");
            var display = mock(PaymentMethod.Card.class);
            when(display.getBrand()).thenReturn("visa");
            when(display.getLast4()).thenReturn("4444");
            when(card.getCard()).thenReturn(display);
            cards.when(() -> PaymentMethod.retrieve(eq("pm_b"), any(RequestOptions.class))).thenReturn(card);

            provider.updateBillingContractCard("sub_target", "cus_payer", "pm_b", "pm_a", "initial", "approved");

            var params = ArgumentCaptor.forClass(SubscriptionUpdateParams.class);
            var options = ArgumentCaptor.forClass(RequestOptions.class);
            verify(subscription).update(params.capture(), options.capture());
            assertThat(params.getValue().toMap()).containsOnlyKeys(
                    "default_payment_method", "proration_behavior", "metadata");
            assertThat(params.getValue().getDefaultPaymentMethod()).isEqualTo("pm_b");
            assertThat(params.getValue().getProrationBehavior()).isEqualTo(SubscriptionUpdateParams.ProrationBehavior.NONE);
            assertThat(options.getValue().getIdempotencyKey()).isEqualTo("billing-contract-card-sub_target-initial");
        }
    }

    @Test
    void refusesToUseCustomerDefaultOrZeroAmountTrialInvoice() throws Exception {
        var subscription = billableSubscription("pm_a", 0);
        try (var subscriptions = mockStatic(Subscription.class)) {
            subscriptions.when(() -> Subscription.retrieve(eq("sub_target"), any(SubscriptionRetrieveParams.class),
                    any(RequestOptions.class))).thenReturn(subscription);
            assertThat(provider.readBillingContractCards("sub_target", "cus_payer")).isEmpty();
            when(subscription.getDefaultPaymentMethod()).thenReturn(null);
            when(subscription.getLatestInvoiceObject().getAmountPaid()).thenReturn(1000L);
            assertThat(provider.readBillingContractCards("sub_target", "cus_payer")).isEmpty();
            assertThatThrownBy(() -> provider.updateBillingContractCard("sub_target", "cus_payer", "pm_b", "pm_a",
                    "initial", "approved")).isInstanceOf(BusinessException.class);
            verify(subscription, never()).update(any(SubscriptionUpdateParams.class), any(RequestOptions.class));
        }
    }

    private Subscription billableSubscription(String paymentMethod, long amountPaid) {
        var subscription = mock(Subscription.class);
        when(subscription.getId()).thenReturn("sub_target");
        when(subscription.getCustomer()).thenReturn("cus_payer");
        when(subscription.getStatus()).thenReturn("active");
        when(subscription.getCollectionMethod()).thenReturn("charge_automatically");
        when(subscription.getDefaultPaymentMethod()).thenReturn(paymentMethod);
        var invoice = mock(Invoice.class);
        when(invoice.getStatus()).thenReturn("paid");
        when(invoice.getCustomer()).thenReturn("cus_payer");
        when(invoice.getSubscription()).thenReturn("sub_target");
        when(invoice.getAmountPaid()).thenReturn(amountPaid);
        when(subscription.getLatestInvoiceObject()).thenReturn(invoice);
        return subscription;
    }
}
