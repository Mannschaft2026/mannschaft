package com.mannschaft.app.payment.stripe;

import com.stripe.model.Invoice;
import com.stripe.model.InvoiceLineItem;
import com.stripe.model.InvoiceLineItemCollection;
import com.stripe.model.Subscription;
import com.stripe.model.SubscriptionItem;
import com.stripe.model.SubscriptionItemCollection;
import com.stripe.param.InvoiceCreatePreviewParams;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mockStatic;

class StripePlanPreviewLinePricingTest {
    @Test
    void Stripeの見積明細で税率と割引の参照および金額を保持する() throws Exception {
        var item = new SubscriptionItem();
        item.setId("si_current");
        var price = new com.stripe.model.Price();
        price.setId("price_current");
        item.setPrice(price);
        var items = new SubscriptionItemCollection();
        items.setData(List.of(item));
        items.setHasMore(false);
        var subscription = new Subscription();
        subscription.setItems(items);

        var tax = new InvoiceLineItem.TaxAmount();
        tax.setTaxRate("txr_inclusive");
        tax.setAmount(100L);
        tax.setInclusive(true);
        var discount = new InvoiceLineItem.DiscountAmount();
        discount.setDiscount("di_current");
        discount.setAmount(100L);
        var line = new InvoiceLineItem();
        line.setCurrency("jpy");
        line.setAmount(1200L);
        line.setAmountExcludingTax(1000L);
        line.setTaxAmounts(List.of(tax));
        line.setDiscountAmounts(List.of(discount));

        var lines = new InvoiceLineItemCollection();
        lines.setData(List.of(line));
        lines.setHasMore(false);
        var totalTax = new Invoice.TotalTaxAmount();
        totalTax.setAmount(100L);
        var invoice = new Invoice();
        invoice.setCurrency("jpy");
        invoice.setAmountDue(1100L);
        invoice.setTotalExcludingTax(1000L);
        invoice.setTotalTaxAmounts(List.of(totalTax));
        invoice.setLines(lines);

        try (var subscriptions = mockStatic(Subscription.class); var invoices = mockStatic(Invoice.class)) {
            subscriptions.when(() -> Subscription.retrieve("sub_current")).thenReturn(subscription);
            invoices.when(() -> Invoice.createPreview(any(InvoiceCreatePreviewParams.class))).thenReturn(invoice);
            var quote = new StripePaymentProviderImpl().previewSubscriptionPlanChange(
                    "sub_current", "price_target", 1L, "always_invoice", 1797721500L);

            assertThat(quote.lines()).singleElement().satisfies(preview -> {
                assertThat(preview.taxes()).containsExactly(
                        new StripePaymentProvider.InvoicePreviewTax("txr_inclusive", 100L, true));
                assertThat(preview.discounts()).containsExactly(
                        new StripePaymentProvider.InvoicePreviewDiscount("di_current", 100L));
            });
            assertThat(quote.nextInvoice().lines()).isEqualTo(quote.lines());
        }
    }
    @Test
    void 詳細が揃わない従来の見積りではStripeの請求書を作らない() {
        var previous = new StripePaymentProvider.InvoicePreviewLine(
                "jpy", 1100L, 1000L, 1L, 1L, 2L, true, "invoiceitem", "price", "difference");
        var approval = new StripePaymentProvider.ManualPlanInvoiceTerms("operation", "contract", "cus_current",
                "sub_current", "pm_approved", "JPY", 1100, 1000, 100, List.of(previous));
        try (var invoices = mockStatic(Invoice.class)) {
            org.assertj.core.api.Assertions.assertThatThrownBy(
                    () -> new StripePaymentProviderImpl().prepareManualPlanInvoice(approval))
                    .isInstanceOf(com.mannschaft.app.common.BusinessException.class);
            invoices.verifyNoInteractions();
        }
    }

}
