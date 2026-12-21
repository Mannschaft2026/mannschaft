package com.mannschaft.app.billing.campaign.stripe;

import static org.junit.jupiter.api.Assertions.*;
import com.stripe.param.InvoiceCreateParams;
import com.stripe.param.InvoiceAddLinesParams.Line.PriceData.TaxBehavior;
import org.junit.jupiter.api.Test;

class InitialInvoiceParamsTest {
    @Test void draftExcludesOtherPendingItems() {
        var p = InitialInvoiceParams.draft("cus_test", "jpy", 7);
        assertFalse(p.getAutoAdvance());
        assertEquals(InvoiceCreateParams.CollectionMethod.SEND_INVOICE, p.getCollectionMethod());
        assertEquals(InvoiceCreateParams.PendingInvoiceItemsBehavior.EXCLUDE, p.getPendingInvoiceItemsBehavior());
        assertEquals("cus_test", p.getCustomer());
        assertEquals(7L, p.getDaysUntilDue());
    }
    @Test void linePreservesProductTaxAndCoupon() {
        var p = InitialInvoiceParams.line("prod_test", "jpy", 355, TaxBehavior.EXCLUSIVE, "txr_test", "coupon_test");
        assertEquals(1, p.getLines().size());
        var line = p.getLines().get(0);
        assertEquals("prod_test", line.getPriceData().getProduct());
        assertEquals(355L, line.getPriceData().getUnitAmount());
        assertEquals(TaxBehavior.EXCLUSIVE, line.getPriceData().getTaxBehavior());
        assertEquals(java.util.List.of("txr_test"), line.getTaxRates());
        assertEquals("coupon_test", ((com.stripe.param.InvoiceAddLinesParams.Line.Discount)((java.util.List<?>) line.getDiscounts()).get(0)).getCoupon());
    }
    @Test void rejectsUnspecifiedTaxAndNegativeAmount() {
        assertThrows(IllegalArgumentException.class, () -> InitialInvoiceParams.line("p", "jpy", -1, TaxBehavior.INCLUSIVE, "t", null));
        assertThrows(IllegalArgumentException.class, () -> InitialInvoiceParams.line("p", "jpy", 1, TaxBehavior.UNSPECIFIED, "t", null));
    }
}
