package com.mannschaft.app.billing.api;

import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;

import com.stripe.exception.StripeException;
import com.stripe.model.Price;
import com.stripe.model.TaxRate;
import com.stripe.model.SubscriptionSchedule;
import com.stripe.model.PaymentIntent;
import com.stripe.model.SetupIntent;
import com.stripe.model.PaymentMethod;
import com.stripe.model.Subscription;
import com.stripe.model.checkout.Session;
import com.stripe.net.RequestOptions;
import com.stripe.param.SubscriptionScheduleCreateParams;
import com.stripe.param.SubscriptionScheduleListParams;
import com.stripe.param.TaxRateListParams;
import com.stripe.param.checkout.SessionCreateParams;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 承認済み見積の税込初回額と翌月以降の Price を Stripe に固定する。未接続の内部境界。 */
@Component
@RequiredArgsConstructor
class BillingApprovedCheckoutStripeGateway {
    private final Clock clock;
    record Terms(UUID attemptId, UUID contractId, UUID quoteId, UUID approvalId, String scopeKind, long scopeId,
                 String customer, String price, String taxRate, String taxName, int taxBasisPoints,
                 long initialAmount, long monthlyAmount, String currency, Instant nextStart, Instant expiresAt,
                 String productName, String successUrl, String cancelUrl) { }

    Session retrieveCheckout(String sessionId) throws StripeException {
        if (blank(sessionId)) throw new IllegalArgumentException("session required");
        return Session.retrieve(sessionId);
    }
    PaymentIntent retrievePaymentIntent(String id) throws StripeException { return PaymentIntent.retrieve(id); }
    SetupIntent retrieveSetupIntent(String id) throws StripeException { return SetupIntent.retrieve(id); }
    PaymentMethod retrievePaymentMethod(String id) throws StripeException { return PaymentMethod.retrieve(id); }
    SubscriptionSchedule retrieveSchedule(String id) throws StripeException { return SubscriptionSchedule.retrieve(id); }

    /** Customer の既存 Schedule を状態で絞らず、欠落や停止したページを成功扱いにしない。 */
    List<SubscriptionSchedule> listSchedules(String customer) throws StripeException {
        if (blank(customer)) throw new IllegalArgumentException("customer required");
        var schedules = new ArrayList<SubscriptionSchedule>();
        var seen = new HashSet<String>();
        var params = SubscriptionScheduleListParams.builder().setCustomer(customer).setLimit(100L);
        while (true) {
            var page = SubscriptionSchedule.list(params.build());
            if (page == null || page.getData() == null || page.getHasMore() == null) {
                throw new IllegalStateException("Schedule の一覧が完全ではありません");
            }
            for (var schedule : page.getData()) {
                if (schedule == null || blank(schedule.getId()) || !seen.add(schedule.getId())) {
                    throw new IllegalStateException("Schedule 一覧の識別子が一致しません");
                }
                schedules.add(schedule);
            }
            if (!page.getHasMore()) return schedules;
            if (page.getData().isEmpty()) {
                throw new IllegalStateException("Schedule 一覧の次ページを特定できません");
            }
            params.setStartingAfter(page.getData().getLast().getId());
        }
    }

    Subscription retrieveSubscription(String id) throws StripeException { return Subscription.retrieve(id); }
    void verifyScheduleTerms(Terms terms, boolean livemode) throws StripeException { validate(terms); verifyStripeTerms(terms, livemode); }

    Session createCheckout(Terms t) throws StripeException {
        validate(t);
        if (blank(t.successUrl()) || blank(t.cancelUrl())) throw new IllegalArgumentException("return URLs required");
        verifyStripeTerms(t, null);
        Map<String, String> metadata = metadataOf(t);
        var params = SessionCreateParams.builder().setCustomer(t.customer()).setCurrency("jpy")
                .setSuccessUrl(t.successUrl()).setCancelUrl(t.cancelUrl()).setExpiresAt(t.expiresAt().getEpochSecond()).putAllMetadata(metadata);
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

    SubscriptionSchedule createSchedule(Terms t, String paymentMethod, boolean livemode, Instant postBefore) throws StripeException {
        validate(t);
        if (paymentMethod == null || paymentMethod.isBlank()) throw new IllegalArgumentException("payment method required");
        requireSchedulePostWindow(t, postBefore);
        verifyStripeTerms(t, livemode);
        var phase = SubscriptionScheduleCreateParams.Phase.builder().setDefaultPaymentMethod(paymentMethod).setIterations(1L)
                .putAllMetadata(metadataOf(t))
                .addItem(SubscriptionScheduleCreateParams.Phase.Item.builder().setPrice(t.price()).setQuantity(1L)
                        .addTaxRate(t.taxRate()).build()).build();
        var params = SubscriptionScheduleCreateParams.builder().setCustomer(t.customer()).setStartDate(t.nextStart().getEpochSecond())
                .setEndBehavior(SubscriptionScheduleCreateParams.EndBehavior.RELEASE).putAllMetadata(metadataOf(t)).addPhase(phase).build();
        // Price/TaxRate の取得中に境界をまたいでも、新規作成は送らない。
        requireSchedulePostWindow(t, postBefore);
        return SubscriptionSchedule.create(params, options("schedule", t.attemptId()));
    }

    private void requireSchedulePostWindow(Terms terms, Instant postBefore) {
        Instant now = clock.instant();
        if (postBefore == null || !now.isBefore(postBefore) || !now.isBefore(terms.nextStart())) {
            throw new IllegalStateException("継続予約の再送期限が過ぎました");
        }
    }

    private void verifyStripeTerms(Terms t, Boolean livemode) throws StripeException {
        Price p = Price.retrieve(t.price()); TaxRate tax = TaxRate.retrieve(t.taxRate());
        if ((livemode != null && (!Objects.equals(livemode, p.getLivemode()) || !Objects.equals(livemode, tax.getLivemode())))
                || !Boolean.TRUE.equals(p.getActive()) || !"jpy".equalsIgnoreCase(p.getCurrency())
                || !Objects.equals(p.getUnitAmount(), t.monthlyAmount())
                || !("inclusive".equals(p.getTaxBehavior()) || "unspecified".equals(p.getTaxBehavior()))
                || p.getRecurring() == null || !"month".equals(p.getRecurring().getInterval())
                || !Objects.equals(p.getRecurring().getIntervalCount(), 1L)
                || !Boolean.TRUE.equals(tax.getActive()) || !Boolean.TRUE.equals(tax.getInclusive())
                || !"JP".equals(tax.getCountry()) || !Objects.equals(t.taxName(), tax.getDisplayName())
                || tax.getPercentage() == null || tax.getPercentage().multiply(BigDecimal.valueOf(100)).compareTo(BigDecimal.valueOf(t.taxBasisPoints())) != 0) {
            throw new IllegalStateException("Stripe price or tax differs from approved terms");
        }
    }
    private void validate(Terms t) {
        if (t == null || t.attemptId() == null || t.contractId() == null || t.quoteId() == null || t.approvalId() == null
                || !java.util.Set.of("USER", "TEAM", "ORG").contains(t.scopeKind()) || t.scopeId() <= 0
                || blank(t.customer()) || blank(t.price())
                || blank(t.taxRate()) || blank(t.taxName()) || t.taxBasisPoints() <= 0 || t.taxBasisPoints() > 10000
                || blank(t.productName())
                || t.initialAmount() < 0 || t.monthlyAmount() <= 0 || !"JPY".equalsIgnoreCase(t.currency()) || t.nextStart() == null
                || t.expiresAt() == null || !t.expiresAt().isBefore(t.nextStart()))
            throw new IllegalArgumentException("invalid approved checkout terms");
        var start = t.nextStart().atZone(UserZoneLocalDateTimeParser.SERVER_ZONE);
        if (start.getDayOfMonth() != 1 || !start.toLocalTime().equals(java.time.LocalTime.MIDNIGHT))
            throw new IllegalArgumentException("invalid billing start");
    }
    private boolean blank(String s) { return s == null || s.isBlank(); }
    /** 承認前に全ページを検索し、税条件に一致する正本が一つだけのとき ID を返す。 */
    String resolveUniqueTaxRate(String name, int basisPoints) throws StripeException {
        if (blank(name) || basisPoints <= 0 || basisPoints > 10000) throw new IllegalArgumentException("invalid tax terms");
        String cursor = null, match = null;
        var seen = new java.util.HashSet<String>();
        do {
            var query = TaxRateListParams.builder().setActive(true).setLimit(100L);
            if (cursor != null) query.setStartingAfter(cursor);
            var page = TaxRate.list(query.build());
            if (page == null || page.getData() == null || page.getHasMore() == null) throw new IllegalStateException("incomplete tax rate list");
            for (TaxRate tax : page.getData()) {
                if (tax == null || blank(tax.getId()) || !seen.add(tax.getId())) throw new IllegalStateException("invalid tax rate list");
                if (Boolean.TRUE.equals(tax.getActive()) && Boolean.TRUE.equals(tax.getInclusive())
                        && "JP".equals(tax.getCountry()) && name.equals(tax.getDisplayName())
                        && tax.getPercentage() != null && tax.getPercentage().multiply(BigDecimal.valueOf(100)).compareTo(BigDecimal.valueOf(basisPoints)) == 0) {
                    if (match != null) throw new IllegalStateException("ambiguous tax rate");
                    match = tax.getId();
                }
            }
            if (!Boolean.TRUE.equals(page.getHasMore())) break;
            if (page.getData().isEmpty()) throw new IllegalStateException("incomplete tax rate list");
            cursor = page.getData().get(page.getData().size() - 1).getId();
        } while (true);
        if (match == null) throw new IllegalStateException("tax rate not found");
        return match;
    }
    static Map<String,String> metadataOf(Terms t) {
        return Map.ofEntries(Map.entry("billingCheckoutAttemptId", t.attemptId().toString()), Map.entry("billingContractId", t.contractId().toString()),
                Map.entry("billingQuoteId", t.quoteId().toString()), Map.entry("billingApprovalId", t.approvalId().toString()),
                Map.entry("scopeKind", t.scopeKind()), Map.entry("scopeId", Long.toString(t.scopeId())),
                Map.entry("initialAmount", Long.toString(t.initialAmount())), Map.entry("monthlyAmount", Long.toString(t.monthlyAmount())),
                Map.entry("nextStart", Long.toString(t.nextStart().getEpochSecond())), Map.entry("stripePrice", t.price()),
                Map.entry("stripeTaxRate", t.taxRate()), Map.entry("taxBasisPoints", Integer.toString(t.taxBasisPoints())), Map.entry("taxName", t.taxName()));
    }
    private RequestOptions options(String kind, UUID attempt) {
        return RequestOptions.builder().setIdempotencyKey("billing-approved-" + kind + "-" + attempt).build();
    }
}
