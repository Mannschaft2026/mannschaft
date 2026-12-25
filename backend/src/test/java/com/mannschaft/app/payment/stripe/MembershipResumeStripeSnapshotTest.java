package com.mannschaft.app.payment.stripe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import com.mannschaft.app.common.BusinessException;
import com.stripe.model.Invoice;
import com.stripe.model.InvoiceLineItem;
import com.stripe.model.InvoiceLineItemCollection;
import com.stripe.model.Price;
import com.stripe.model.Subscription;
import com.stripe.model.SubscriptionItem;
import com.stripe.model.SubscriptionItemCollection;
import com.stripe.param.InvoiceCreatePreviewParams;
import java.util.List;
import org.junit.jupiter.api.Test;

class MembershipResumeStripeSnapshotTest {
    @Test void 実際の次回請求と支払手段を取得し不完全な明細は拒否する() throws Exception {
        Subscription sub = mock(Subscription.class);
        SubscriptionItemCollection items = mock(SubscriptionItemCollection.class);
        SubscriptionItem item = mock(SubscriptionItem.class);
        Price price = mock(Price.class);
        Price.Recurring recurring = mock(Price.Recurring.class);
        Subscription.TransferData transfer = mock(Subscription.TransferData.class);
        Subscription.PauseCollection pause = mock(Subscription.PauseCollection.class);
        Invoice invoice = mock(Invoice.class);
        InvoiceLineItemCollection lines = mock(InvoiceLineItemCollection.class);
        InvoiceLineItem line = mock(InvoiceLineItem.class);
        when(sub.getId()).thenReturn("sub_1"); when(sub.getCustomer()).thenReturn("cus_1");
        when(sub.getStatus()).thenReturn("active"); when(sub.getDefaultPaymentMethod()).thenReturn("pm_1");
        when(sub.getItems()).thenReturn(items); when(items.getData()).thenReturn(List.of(item));
        when(sub.getCurrentPeriodEnd()).thenReturn(2000000000L);
        when(sub.getTransferData()).thenReturn(transfer); when(transfer.getDestination()).thenReturn("acct_1");
        when(sub.getPauseCollection()).thenReturn(pause); when(pause.getBehavior()).thenReturn("void");
        when(item.getId()).thenReturn("si_1"); when(item.getPrice()).thenReturn(price); when(item.getQuantity()).thenReturn(1L);
        when(price.getId()).thenReturn("price_1"); when(price.getUnitAmount()).thenReturn(1000L);
        when(price.getCurrency()).thenReturn("jpy"); when(price.getBillingScheme()).thenReturn("per_unit");
        when(price.getRecurring()).thenReturn(recurring); when(recurring.getInterval()).thenReturn("month");
        when(recurring.getIntervalCount()).thenReturn(1L); when(recurring.getUsageType()).thenReturn("licensed");
        when(invoice.getAmountDue()).thenReturn(1000L); when(invoice.getCurrency()).thenReturn("jpy");
        when(invoice.getLines()).thenReturn(lines); when(lines.getData()).thenReturn(List.of(line));
        when(line.getSubscriptionItem()).thenReturn("si_1"); when(line.getAmount()).thenReturn(1000L);
        try (var subs = mockStatic(Subscription.class); var invoices = mockStatic(Invoice.class)) {
            subs.when(() -> Subscription.retrieve("sub_1")).thenReturn(sub);
            invoices.when(() -> Invoice.createPreview(any(InvoiceCreatePreviewParams.class))).thenReturn(invoice);
            var result = new StripePaymentProviderImpl().retrieveMembershipResumeSnapshot("sub_1");
            assertThat(result.amountDue()).isEqualTo(1000L);
            assertThat(result.paymentMethodId()).isEqualTo("pm_1");
            assertThat(result.items()).singleElement().satisfies(i -> assertThat(i.unitAmount()).isEqualTo(1000L));
            when(sub.getDefaultPaymentMethod()).thenReturn(null);
            when(sub.getDefaultSource()).thenReturn("card_legacy");
            assertThatThrownBy(() -> new StripePaymentProviderImpl().retrieveMembershipResumeSnapshot("sub_1"))
                    .isInstanceOf(BusinessException.class);
            when(sub.getDefaultSource()).thenReturn(null);
            when(sub.getDefaultPaymentMethod()).thenReturn("pm_1");
            when(invoice.getAmountDue()).thenReturn(1100L);
            assertThatThrownBy(() -> new StripePaymentProviderImpl().retrieveMembershipResumeSnapshot("sub_1"))
                    .isInstanceOf(BusinessException.class);
            when(invoice.getAmountDue()).thenReturn(1000L);
            when(sub.getSchedule()).thenReturn("sub_sched_future");
            assertThatThrownBy(() -> new StripePaymentProviderImpl().retrieveMembershipResumeSnapshot("sub_1"))
                    .isInstanceOf(BusinessException.class);
            when(sub.getSchedule()).thenReturn(null);
            when(items.getHasMore()).thenReturn(true);
            assertThatThrownBy(() -> new StripePaymentProviderImpl().retrieveMembershipResumeSnapshot("sub_1"))
                    .isInstanceOf(BusinessException.class);
        }
    }
}
