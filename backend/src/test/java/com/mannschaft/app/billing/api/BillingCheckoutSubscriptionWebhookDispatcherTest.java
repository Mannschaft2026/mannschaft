package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.stripe.model.*;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BillingCheckoutSubscriptionWebhookDispatcherTest {
    @Test void 他契約は処理せず署名不正はStripe取得の前に拒否する() {
        var provider = mock(StripePaymentProvider.class); var stripe = mock(BillingApprovedCheckoutStripeGateway.class);
        var tx = mock(BillingCheckoutSubscriptionBindingService.class); var mapper = new ObjectMapper();
        var dispatcher = new BillingCheckoutSubscriptionWebhookDispatcher(provider, stripe, tx, mapper);
        String json = "{\"id\":\"evt_other\",\"type\":\"customer.subscription.created\",\"livemode\":false,\"data\":{\"object\":{\"object\":\"subscription\",\"id\":\"sub_other\",\"metadata\":{}}}}";
        when(provider.constructBillingSubscriptionEvent(json, "ok")).thenReturn(new StripePaymentProvider.BillingSubscriptionWebhookEventInfo(
                "evt_other", "customer.subscription.created", false, null, null, "sub_other", null, null, null));
        assertThat(dispatcher.handle(json, "ok")).isFalse();
        when(provider.constructBillingSubscriptionEvent(json, "bad")).thenThrow(new IllegalArgumentException("signature"));
        assertThatThrownBy(() -> dispatcher.handle(json, "bad")).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(stripe, tx);
    }
    @Test void 署名済みSubscriptionとScheduleとPMの正本が一致したときだけ受け渡す() throws Exception {
        var provider = mock(StripePaymentProvider.class); var stripe = mock(BillingApprovedCheckoutStripeGateway.class);
        var tx = mock(BillingCheckoutSubscriptionBindingService.class); var mapper = new ObjectMapper();
        var dispatcher = new BillingCheckoutSubscriptionWebhookDispatcher(provider, stripe, tx, mapper);
        UUID attempt = UUID.randomUUID();
        var metadata = Map.of("billingCheckoutAttemptId", attempt.toString(), "taxName", "消費税", "taxBasisPoints", "1000");
        String json = mapper.writeValueAsString(Map.of("id", "evt_fixed", "type", "customer.subscription.created", "livemode", false,
                "data", Map.of("object", Map.of("object", "subscription", "id", "sub_fixed", "metadata", metadata))));
        when(provider.constructBillingSubscriptionEvent(json, "sig")).thenReturn(new StripePaymentProvider.BillingSubscriptionWebhookEventInfo(
                "evt_fixed", "customer.subscription.created", false, null, null, "sub_fixed", null, null, null));
        var sub = mock(Subscription.class); var schedule = mock(SubscriptionSchedule.class); var pm = mock(PaymentMethod.class);
        var items = mock(SubscriptionItemCollection.class); var item = mock(SubscriptionItem.class); var price = mock(Price.class);
        var recurring = mock(Price.Recurring.class); var tax = mock(TaxRate.class); var phase = mock(SubscriptionSchedule.Phase.class);
        when(stripe.retrieveSubscription("sub_fixed")).thenReturn(sub); when(sub.getId()).thenReturn("sub_fixed");
        when(sub.getStatus()).thenReturn("active"); when(sub.getLivemode()).thenReturn(false); when(sub.getSchedule()).thenReturn("sched_fixed");
        when(sub.getCustomer()).thenReturn("cus_fixed"); when(sub.getDefaultPaymentMethod()).thenReturn("pm_fixed"); when(sub.getMetadata()).thenReturn(metadata);
        when(sub.getCurrentPeriodStart()).thenReturn(100L); when(sub.getCurrentPeriodEnd()).thenReturn(200L);
        when(sub.getItems()).thenReturn(items); when(items.getHasMore()).thenReturn(false); when(items.getData()).thenReturn(List.of(item));
        when(item.getPrice()).thenReturn(price); when(item.getQuantity()).thenReturn(1L); when(item.getTaxRates()).thenReturn(List.of(tax));
        when(price.getId()).thenReturn("price_fixed"); when(price.getCurrency()).thenReturn("jpy"); when(price.getUnitAmount()).thenReturn(3300L);
        when(price.getLivemode()).thenReturn(false); when(price.getTaxBehavior()).thenReturn("inclusive");
        when(price.getRecurring()).thenReturn(recurring); when(recurring.getInterval()).thenReturn("month"); when(recurring.getIntervalCount()).thenReturn(1L);
        when(tax.getId()).thenReturn("txr_fixed"); when(tax.getInclusive()).thenReturn(true);
        when(tax.getLivemode()).thenReturn(false); when(tax.getCountry()).thenReturn("JP"); when(tax.getDisplayName()).thenReturn("消費税"); when(tax.getPercentage()).thenReturn(BigDecimal.TEN);
        when(stripe.retrieveSchedule("sched_fixed")).thenReturn(schedule); when(schedule.getId()).thenReturn("sched_fixed");
        when(schedule.getStatus()).thenReturn("active"); when(schedule.getSubscription()).thenReturn("sub_fixed"); when(schedule.getCustomer()).thenReturn("cus_fixed");
        when(schedule.getLivemode()).thenReturn(false); when(schedule.getMetadata()).thenReturn(metadata); when(schedule.getPhases()).thenReturn(List.of(phase));
        when(phase.getStartDate()).thenReturn(100L); when(phase.getEndDate()).thenReturn(200L); when(phase.getDefaultPaymentMethod()).thenReturn("pm_fixed"); when(phase.getMetadata()).thenReturn(metadata);
        var phaseItem = mock(SubscriptionSchedule.Phase.Item.class);
        when(phase.getItems()).thenReturn(List.of(phaseItem)); when(phaseItem.getPrice()).thenReturn("price_fixed");
        when(phaseItem.getQuantity()).thenReturn(1L); when(phaseItem.getTaxRates()).thenReturn(List.of(tax));
        when(stripe.retrievePaymentMethod("pm_fixed")).thenReturn(pm); when(pm.getId()).thenReturn("pm_fixed"); when(pm.getCustomer()).thenReturn("cus_fixed"); when(pm.getLivemode()).thenReturn(false);
        assertThat(dispatcher.handle(json, "sig")).isTrue(); verify(tx).bind(eq(attempt), any());
        when(pm.getCustomer()).thenReturn("cus_other");
        assertThatThrownBy(() -> dispatcher.handle(json, "sig")).isInstanceOf(StripeWebhookRetryableException.class);
        verify(tx, times(1)).bind(any(), any());
    }
}
