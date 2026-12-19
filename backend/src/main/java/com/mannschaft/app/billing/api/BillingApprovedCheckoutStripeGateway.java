package com.mannschaft.app.billing.api;

import com.stripe.exception.StripeException;
import com.stripe.model.Price;
import com.stripe.model.TaxRate;
import com.stripe.model.SubscriptionSchedule;
import com.stripe.model.checkout.Session;
import com.stripe.net.RequestOptions;
import com.stripe.param.SubscriptionScheduleCreateParams;
import com.stripe.param.checkout.SessionCreateParams;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** 承認済み見積の税込初回額と翌月以降の Price を Stripe に固定する。未接続の内部境界。 */
@Component
class BillingApprovedCheckoutStripeGateway {
    record Terms(UUID attemptId, UUID contractId, UUID quoteId, UUID approvalId, String scopeKind, long scopeId,
                 String customer, String price, String taxRate,
                 long initialAmount, long monthlyAmount, String currency, Instant nextStart,
                 String productName, String successUrl, String cancelUrl) { }

    Session createCheckout(Terms t) throws StripeException {
        validate(t);
        verifyStripeTerms(t);
        Map<String, String> metadata = metadata(t);
        var params = SessionCreateParams.builder().setCustomer(t.customer()).setCurrency("jpy")
                .setSuccessUrl(t.successUrl()).setCancelUrl(t.cancelUrl()).putAllMetadata(metadata);
        if (t.initialAmount() == 0) {
            params.setMode(SessionCreateParams.Mode.SETUP)
                    .setSetupIntentData(SessionCreateParams.SetupIntentData.builder().putAllMetadata(metadata).build());
        } else {
            var priceData = SessionCreateParams.LineItem.PriceData.builder().setCurrency("jpy")
                    .setUnitAmount(t.initialAmount()).setTaxBehavior(SessionCreateParams.LineItem.PriceData.TaxBehavior.INCLUSIVE)
                    .setProductData(SessionCreateParams.LineItem.PriceData.ProductData.builder().setName(t.productName()).build()).build();
            params.setMode(SessionCreateParams.Mode.PAYMENT)
                    .addLineItem(SessionCreateParams.LineItem.builder().setQuantity(1L).setPriceData(priceData).addTaxRate(t.taxRate()).build())
                    .setPaymentIntentData(SessionCreateParams.PaymentIntentData.builder().putAllMetadata(metadata)
                            .setSetupFutureUsage(SessionCreateParams.PaymentIntentData.SetupFutureUsage.OFF_SESSION).build())
                    .setInvoiceCreation(SessionCreateParams.InvoiceCreation.builder().setEnabled(true)
                            .setInvoiceData(SessionCreateParams.InvoiceCreation.InvoiceData.builder().putAllMetadata(metadata).build()).build());
        }
        return Session.create(params.build(), options("checkout", t.attemptId()));
    }

    SubscriptionSchedule createSchedule(Terms t, String paymentMethod) throws StripeException {
        validate(t);
        if (paymentMethod == null || paymentMethod.isBlank()) throw new IllegalArgumentException("payment method required");
        verifyStripeTerms(t);
        var phase = SubscriptionScheduleCreateParams.Phase.builder().setDefaultPaymentMethod(paymentMethod).setIterations(1L)
                .putAllMetadata(metadata(t))
                .addItem(SubscriptionScheduleCreateParams.Phase.Item.builder().setPrice(t.price()).setQuantity(1L)
                        .addTaxRate(t.taxRate()).build()).build();
        var params = SubscriptionScheduleCreateParams.builder().setCustomer(t.customer()).setStartDate(t.nextStart().getEpochSecond())
                .setEndBehavior(SubscriptionScheduleCreateParams.EndBehavior.RELEASE).putAllMetadata(metadata(t)).addPhase(phase).build();
        return SubscriptionSchedule.create(params, options("schedule", t.attemptId()));
    }

    private void verifyStripeTerms(Terms t) throws StripeException {
        Price p = Price.retrieve(t.price()); TaxRate tax = TaxRate.retrieve(t.taxRate());
        if (!Boolean.TRUE.equals(p.getActive()) || !"jpy".equalsIgnoreCase(p.getCurrency())
                || !Objects.equals(p.getUnitAmount(), t.monthlyAmount())
                || !("inclusive".equals(p.getTaxBehavior()) || "unspecified".equals(p.getTaxBehavior()))
                || p.getRecurring() == null || !"month".equals(p.getRecurring().getInterval())
                || !Objects.equals(p.getRecurring().getIntervalCount(), 1L)
                || !Boolean.TRUE.equals(tax.getActive()) || !Boolean.TRUE.equals(tax.getInclusive())
                || tax.getPercentage() == null || tax.getPercentage().compareTo(BigDecimal.TEN) != 0) {
            throw new IllegalStateException("Stripe price or tax differs from approved terms");
        }
    }
    private void validate(Terms t) {
        if (t == null || t.attemptId() == null || t.contractId() == null || t.quoteId() == null || t.approvalId() == null
                || !java.util.Set.of("USER", "TEAM", "ORG").contains(t.scopeKind()) || t.scopeId() <= 0
                || blank(t.customer()) || blank(t.price())
                || blank(t.taxRate()) || blank(t.productName()) || blank(t.successUrl()) || blank(t.cancelUrl())
                || t.initialAmount() < 0 || t.monthlyAmount() <= 0 || !"JPY".equalsIgnoreCase(t.currency()) || t.nextStart() == null)
            throw new IllegalArgumentException("invalid approved checkout terms");
        var start = t.nextStart().atZone(ZoneId.of("Asia/Tokyo"));
        if (start.getDayOfMonth() != 1 || !start.toLocalTime().equals(java.time.LocalTime.MIDNIGHT))
            throw new IllegalArgumentException("invalid billing start");
    }
    private boolean blank(String s) { return s == null || s.isBlank(); }
    private Map<String,String> metadata(Terms t) {
        return Map.of("billingCheckoutAttemptId", t.attemptId().toString(), "billingContractId", t.contractId().toString(),
                "billingQuoteId", t.quoteId().toString(), "billingApprovalId", t.approvalId().toString(),
                "scopeKind", t.scopeKind(), "scopeId", Long.toString(t.scopeId()),
                "initialAmount", Long.toString(t.initialAmount()), "monthlyAmount", Long.toString(t.monthlyAmount()),
                "nextStart", Long.toString(t.nextStart().getEpochSecond()), "stripePrice", t.price());
    }
    private RequestOptions options(String kind, UUID attempt) {
        return RequestOptions.builder().setIdempotencyKey("billing-approved-" + kind + "-" + attempt).build();
    }
}
