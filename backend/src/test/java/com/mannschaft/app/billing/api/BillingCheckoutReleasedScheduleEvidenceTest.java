package com.mannschaft.app.billing.api;

import com.stripe.model.Invoice;
import com.stripe.model.InvoiceLineItem;
import com.stripe.model.PaymentIntent;
import com.stripe.model.Price;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class BillingCheckoutReleasedScheduleEvidenceTest {
    private static final Instant START = Instant.parse("2026-12-31T15:00:00Z");
    private static final Instant END = Instant.parse("2027-01-31T15:00:00Z");

    @ParameterizedTest
    @ValueSource(strings = {"paid", "different_customer", "different_subscription", "incorrect_period", "different_tax",
            "different_price", "unpaid", "out_of_band", "different_card", "different_intent_invoice", "different_mode", "partial"})
    void 同じカードで実際に支払済みの一明細の請求だけを照合する(String condition) {
        var terms = new BillingApprovedCheckoutStripeGateway.Terms(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), "USER", 1, "cus_expected", "price_expected", "txr_expected", "消費税", 1000,
                0, 3300, "JPY", START, START.minusSeconds(60), "プラン", null, null);
        var invoice = new Invoice();
        invoice.setId("in_expected");
        invoice.setCustomer("different_customer".equals(condition) ? "cus_other" : "cus_expected");
        invoice.setSubscription("different_subscription".equals(condition) ? "sub_other" : "sub_expected");
        invoice.setLivemode("different_mode".equals(condition));
        invoice.setBillingReason("subscription_cycle");
        invoice.setStatus("unpaid".equals(condition) ? "open" : "paid");
        invoice.setPaid(!"unpaid".equals(condition));
        invoice.setPaidOutOfBand("out_of_band".equals(condition));
        invoice.setCurrency("jpy");
        invoice.setTotal(3300L);
        invoice.setAmountPaid(3300L);
        invoice.setAmountRemaining(0L);
        invoice.setPaymentIntent("pi_expected");
        var details = new Invoice.SubscriptionDetails();
        details.setMetadata(BillingApprovedCheckoutStripeGateway.metadataOf(terms));
        invoice.setSubscriptionDetails(details);

        var line = new InvoiceLineItem();
        line.setId("il_expected");
        line.setAmount(3300L);
        line.setCurrency("jpy");
        line.setQuantity(1L);
        line.setProration(false);
        var price = new Price();
        price.setId("different_price".equals(condition) ? "price_other" : "price_expected");
        line.setPrice(price);
        var period = new InvoiceLineItem.Period();
        period.setStart(START.getEpochSecond());
        period.setEnd("incorrect_period".equals(condition) ? END.minusSeconds(1).getEpochSecond() : END.getEpochSecond());
        line.setPeriod(period);
        var tax = new InvoiceLineItem.TaxAmount();
        tax.setAmount(300L);
        tax.setInclusive(true);
        tax.setTaxRate("different_tax".equals(condition) ? "txr_other" : "txr_expected");
        line.setTaxAmounts(List.of(tax));
        invoice.setTax(300L);

        var intent = new PaymentIntent();
        intent.setId("pi_expected");
        intent.setInvoice("different_intent_invoice".equals(condition) ? "in_other" : "in_expected");
        intent.setCustomer("cus_expected");
        intent.setPaymentMethod("different_card".equals(condition) ? "pm_other" : "pm_expected");
        intent.setLivemode(false);
        intent.setStatus("succeeded");
        intent.setCurrency("jpy");
        intent.setAmountReceived(3300L);

        var dispatch = new BillingCheckoutAttemptTransactionService.ScheduleDispatch(terms, "pm_expected", false, null, null);
        assertThat(BillingCheckoutReleasedScheduleEvidence.matchesPaidPeriod(dispatch, "sub_expected",
                "subscription_cycle", START, END, invoice, "partial".equals(condition) ? List.of() : List.of(line), intent))
                .isEqualTo("paid".equals(condition));
    }
}
