package com.mannschaft.app.billing.campaign.stripe;

import com.stripe.param.InvoiceAddLinesParams;
import com.stripe.param.InvoiceCreateParams;
import com.stripe.param.InvoiceAddLinesParams.Line.PriceData.TaxBehavior;

/** 初回請求のパラメータのみを構築する。外部操作や金額照合は行わない。 */
final class InitialInvoiceParams {
    private InitialInvoiceParams() {}

    static InvoiceCreateParams draft(String customer, String currency, long daysUntilDue) {
        required(customer); required(currency);
        if (daysUntilDue <= 0) throw new IllegalArgumentException("支払期限は正数が必要");
        return InvoiceCreateParams.builder().setCustomer(customer).setCurrency(currency)
                .setAutoAdvance(false).setCollectionMethod(InvoiceCreateParams.CollectionMethod.SEND_INVOICE)
                .setDaysUntilDue(daysUntilDue)
                .setPendingInvoiceItemsBehavior(InvoiceCreateParams.PendingInvoiceItemsBehavior.EXCLUDE).build();
    }

    static InvoiceAddLinesParams line(String product, String currency, long amount, TaxBehavior behavior,
                                      String taxRate, String coupon) {
        required(product); required(currency); required(taxRate);
        if (amount < 0 || (behavior != TaxBehavior.INCLUSIVE && behavior != TaxBehavior.EXCLUSIVE))
            throw new IllegalArgumentException("金額または税区分が不正");
        var price = InvoiceAddLinesParams.Line.PriceData.builder().setProduct(product).setCurrency(currency)
                .setUnitAmount(amount).setTaxBehavior(behavior).build();
        var line = InvoiceAddLinesParams.Line.builder().setPriceData(price).setQuantity(1L).addTaxRate(taxRate);
        if (coupon != null) {
            required(coupon);
            line.addDiscount(InvoiceAddLinesParams.Line.Discount.builder().setCoupon(coupon).build());
        }
        return InvoiceAddLinesParams.builder().addLine(line.build()).build();
    }

    private static void required(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("必須値が空です");
    }
}
