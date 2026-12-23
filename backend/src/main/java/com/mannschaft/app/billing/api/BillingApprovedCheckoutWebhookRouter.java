package com.mannschaft.app.billing.api;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 新規 Checkout 試行を識別できる署名通知だけを、既存 Billing 投影より先に照合する。 */
@Service
@RequiredArgsConstructor
public class BillingApprovedCheckoutWebhookRouter {
    private final BillingApprovedCheckoutWebhookDispatcher checkout;
    private final BillingCheckoutInitialInvoiceDispatcher initialInvoice;
    private final BillingCheckoutSubscriptionWebhookDispatcher subscription;
    private final BillingCheckoutFirstRenewalInvoiceDispatcher firstRenewal;

    public boolean handle(String eventType, String payload, String signature) {
        if ("checkout.session.completed".equals(eventType)) {
            return checkout.handle(payload, signature);
        }
        if ("customer.subscription.created".equals(eventType)) {
            return subscription.handle(payload, signature);
        }
        if (eventType == null || !eventType.startsWith("invoice.")) {
            return false;
        }
        return initialInvoice.handle(payload, signature)
                || "invoice.paid".equals(eventType) && firstRenewal.handle(payload, signature);
    }
}
