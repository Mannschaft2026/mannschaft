package com.mannschaft.app.billing;

import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class StripeBillingPriceObservationGateway implements BillingPriceObservationGateway {
    private final StripePaymentProvider provider;
    @Override public Observation observe(String subscriptionRef) {
        var o = provider.observeSubscriptionPrice(subscriptionRef);
        return new Observation(o.subscriptionRef(), o.customerRef(), o.items().stream()
                .map(i -> new Item(i.priceRef(), i.unitAmountDecimal(), i.currency())).toList(),
                o.itemsComplete(), PendingChange.valueOf(o.pendingChange()));
    }
}
