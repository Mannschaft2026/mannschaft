package com.mannschaft.app.billing.campaign.stripe;

import static org.junit.jupiter.api.Assertions.*;
import com.stripe.param.InvoiceCreateParams;
import com.stripe.param.InvoiceAddLinesParams.Line.PriceData.TaxBehavior;
import org.junit.jupiter.api.Test;

import java.util.List;

class InitialInvoiceParamsTest {
    @Test void draftExcludesOtherPendingItems() {
        var p = InitialInvoiceParams.draft("cus_test", "jpy", 7, "coupon_test");
        assertFalse(p.getAutoAdvance());
        assertEquals(InvoiceCreateParams.CollectionMethod.SEND_INVOICE, p.getCollectionMethod());
        assertEquals(InvoiceCreateParams.PendingInvoiceItemsBehavior.EXCLUDE, p.getPendingInvoiceItemsBehavior());
        assertEquals("cus_test", p.getCustomer());
        assertEquals(7L, p.getDaysUntilDue());
        var discounts = assertInstanceOf(List.class, p.getDiscounts());
        assertEquals(1, discounts.size());
        assertEquals("coupon_test", assertInstanceOf(InvoiceCreateParams.Discount.class, discounts.getFirst()).getCoupon());
    }
    @Test void linePreservesProductTaxAndAmountBeforeCoupon() {
        var p = InitialInvoiceParams.line("prod_test", "jpy", 444, TaxBehavior.EXCLUSIVE, "txr_test");
        assertEquals(1, p.getLines().size());
        var line = p.getLines().get(0);
        assertEquals("prod_test", line.getPriceData().getProduct());
        assertEquals(444L, line.getPriceData().getUnitAmount());
        assertEquals(TaxBehavior.EXCLUSIVE, line.getPriceData().getTaxBehavior());
        assertEquals(List.of("txr_test"), line.getTaxRates());
        assertNull(line.getDiscounts());
    }
    @Test void rejectsUnspecifiedTaxAndNegativeAmount() {
        assertThrows(IllegalArgumentException.class, () -> InitialInvoiceParams.line("p", "jpy", -1, TaxBehavior.INCLUSIVE, "t"));
        assertThrows(IllegalArgumentException.class, () -> InitialInvoiceParams.line("p", "jpy", 1, TaxBehavior.UNSPECIFIED, "t"));
    }
}
