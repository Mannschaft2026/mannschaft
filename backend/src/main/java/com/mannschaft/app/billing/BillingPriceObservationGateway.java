package com.mannschaft.app.billing;

import java.math.BigDecimal;
import java.util.List;

/** Read-only observation of the current Stripe subscription, without deciding whether it matches. */
public interface BillingPriceObservationGateway {
    Observation observe(String subscriptionRef);
    enum PendingChange { YES, NO, UNKNOWN }
    record Item(String priceRef, BigDecimal unitAmountDecimal, String currency) {}
    /** itemsComplete also requires an active, trialing or past_due Stripe subscription. */
    record Observation(String subscriptionRef, String customerRef, List<Item> items,
                       boolean itemsComplete, PendingChange pendingChange) {
        public Observation { items = List.copyOf(items); }
    }
}
