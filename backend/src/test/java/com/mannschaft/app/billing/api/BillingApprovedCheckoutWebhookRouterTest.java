package com.mannschaft.app.billing.api;

import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class BillingApprovedCheckoutWebhookRouterTest {
    private final BillingApprovedCheckoutWebhookDispatcher checkout = mock(BillingApprovedCheckoutWebhookDispatcher.class);
    private final BillingCheckoutInitialInvoiceDispatcher initial = mock(BillingCheckoutInitialInvoiceDispatcher.class);
    private final BillingCheckoutSubscriptionWebhookDispatcher subscription = mock(BillingCheckoutSubscriptionWebhookDispatcher.class);
    private final BillingCheckoutFirstRenewalInvoiceDispatcher renewal = mock(BillingCheckoutFirstRenewalInvoiceDispatcher.class);
    private final BillingApprovedCheckoutWebhookRouter router =
            new BillingApprovedCheckoutWebhookRouter(checkout, initial, subscription, renewal);

    @Test
    void 初回入金が先着して再送が必要な場合は継続請求へ流さない() {
        var retry = new StripeWebhookRetryableException("初回を再送");
        when(initial.handle("payload", "signature")).thenThrow(retry);

        assertThatThrownBy(() -> router.handle("invoice.paid", "payload", "signature")).isSameAs(retry);
        verifyNoInteractions(renewal, checkout, subscription);
    }

    @Test
    void 初回と継続のどちらも所有しない請求は既存ルーターが扱える() {
        assertThat(router.handle("invoice.paid", "payload", "signature")).isFalse();

        var order = inOrder(initial, renewal);
        order.verify(initial).handle("payload", "signature");
        order.verify(renewal).handle("payload", "signature");
        verifyNoInteractions(checkout, subscription);
    }
}
