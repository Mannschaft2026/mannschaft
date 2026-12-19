package com.mannschaft.app.payment.stripe;

import com.stripe.model.Price;
import com.stripe.model.Subscription;
import com.stripe.model.SubscriptionItem;
import com.stripe.model.SubscriptionItemCollection;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class StripePaidPlanSwitchTest {
    private static Price price(String id) {
        Price p = new Price(); p.setId(id); p.setCurrency("jpy"); p.setActive(true); Price.Recurring r = new Price.Recurring();
        r.setInterval("month"); r.setIntervalCount(1L); p.setRecurring(r); return p;
    }
    private static Subscription sub(String price, String status, String operation) {
        var item = new SubscriptionItem(); item.setId("si_test"); item.setQuantity(2L); item.setPrice(price(price));
        var items = new SubscriptionItemCollection(); items.setData(List.of(item)); items.setHasMore(false);
        var s = new Subscription(); s.setId("sub_test"); s.setCustomer("cus_test"); s.setStatus(status);
        s.setCurrentPeriodStart(100L); s.setCurrentPeriodEnd(200L); s.setItems(items); s.setCancelAtPeriodEnd(false);
        s.setMetadata(operation == null ? Map.of() : Map.of("billingOperationId", operation)); return s;
    }
    @Test void 同一契約と月額を再確認し無按分で一度更新した後に実物を照合する() throws Exception {
        var io = mock(StripePaidPlanSwitch.StripeIo.class);
        when(io.retrieveSubscription("sub_test")).thenReturn(sub("price_old", "active", null), sub("price_new", "active", "op"));
        when(io.retrievePrice("price_new")).thenReturn(price("price_new"));
        var command = new StripePaidPlanSwitch.Command("op", "sub_test", "cus_test", "price_old", "price_new", 2L, 100L, 200L, "billing-plan-switch:op");
        assertThat(new StripePaidPlanSwitch(io, java.time.Clock.fixed(java.time.Instant.ofEpochSecond(150), java.time.ZoneOffset.UTC)).apply(command, true)).isEqualTo(StripePaidPlanSwitch.Outcome.SWITCHED);
        verify(io).update(eq("sub_test"), argThat(p -> p.getProrationBehavior().toString().equalsIgnoreCase("none")
                && p.getBillingCycleAnchor().toString().equalsIgnoreCase("unchanged")), eq("billing-plan-switch:op"));
        verify(io, times(2)).retrieveSubscription("sub_test");
    }
    @Test void 更新結果不明は再送せず終端の初回のみ確実に不能とする() throws Exception {
        var io = mock(StripePaidPlanSwitch.StripeIo.class);
        var command = new StripePaidPlanSwitch.Command("op", "sub_test", "cus_test", "price_old", "price_new", 2L, 100L, 200L, "billing-plan-switch:op");
        when(io.retrieveSubscription("sub_test")).thenReturn(sub("price_old", "canceled", null));
        assertThat(new StripePaidPlanSwitch(io, java.time.Clock.fixed(java.time.Instant.ofEpochSecond(150), java.time.ZoneOffset.UTC)).apply(command, true)).isEqualTo(StripePaidPlanSwitch.Outcome.IMPOSSIBLE);
        assertThat(new StripePaidPlanSwitch(io, java.time.Clock.fixed(java.time.Instant.ofEpochSecond(150), java.time.ZoneOffset.UTC)).apply(command, false)).isEqualTo(StripePaidPlanSwitch.Outcome.UNKNOWN);
        verify(io, never()).update(anyString(), any(), anyString());
    }
    @Test void 別顧客や途中変更は送信しない() throws Exception {
        var io = mock(StripePaidPlanSwitch.StripeIo.class);
        var command = new StripePaidPlanSwitch.Command("op", "sub_test", "cus_test", "price_old", "price_new", 2L, 100L, 200L, "billing-plan-switch:op");
        var wrong = sub("price_old", "active", null); wrong.setCustomer("cus_other");
        when(io.retrieveSubscription("sub_test")).thenReturn(wrong);
        assertThat(new StripePaidPlanSwitch(io, java.time.Clock.fixed(java.time.Instant.ofEpochSecond(150), java.time.ZoneOffset.UTC)).apply(command, true))
                .isEqualTo(StripePaidPlanSwitch.Outcome.UNKNOWN);
        verify(io, never()).update(anyString(), any(), anyString());
    }

}
