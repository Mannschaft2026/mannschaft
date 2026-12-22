package com.mannschaft.app.billing.campaign.stripe;

import com.stripe.exception.StripeException;
import com.stripe.model.SubscriptionSchedule;
import com.stripe.model.SetupIntent;
import com.stripe.model.checkout.Session;
import com.stripe.net.RequestOptions;
import com.stripe.param.SubscriptionScheduleCreateParams;
import com.stripe.param.checkout.SessionCreateParams;
import com.stripe.param.common.EmptyParam;
import java.util.Map;

/** 外部決済の setup と将来 schedule の限定的な入口。呼び出し側が本人同意と対象を検証する。 */
final class CampaignStripeSchedule {
    record Setup(String customer, String successUrl, String cancelUrl, long expiresAt, Map<String, String> metadata) {}
    record Schedule(String customer, String paymentMethod, String price, String taxRate, String coupon,
                    long startsAt, long normalStartsAt, Map<String, String> metadata) {}
    record SetupFacts(String id, String customer, String status, String setupIntent, Boolean live, String url) {}
    record SetupIntentFacts(String id, String customer, String status, String paymentMethod, Boolean live) {}
    record ScheduleFacts(String id, String customer, String status, String subscription, Boolean live,
                         Map<String, String> metadata) {}

    static SessionCreateParams setupParams(Setup c) {
        require(c.customer()); require(c.successUrl()); require(c.cancelUrl());
        if (c.expiresAt() <= 0) throw new IllegalArgumentException("期限が不正");
        var b = SessionCreateParams.builder().setMode(SessionCreateParams.Mode.SETUP).setCustomer(c.customer())
                .setSuccessUrl(c.successUrl()).setCancelUrl(c.cancelUrl()).setExpiresAt(c.expiresAt());
        var intent = SessionCreateParams.SetupIntentData.builder();
        Map.copyOf(c.metadata()).forEach((k, v) -> { b.putMetadata(k, v); intent.putMetadata(k, v); });
        return b.setSetupIntentData(intent.build()).build();
    }

    static SubscriptionScheduleCreateParams scheduleParams(Schedule c) {
        require(c.customer()); require(c.paymentMethod()); require(c.price()); require(c.taxRate()); require(c.coupon());
        if (c.startsAt() <= 0 || c.normalStartsAt() <= c.startsAt()) throw new IllegalArgumentException("期間が不正");
        var item = SubscriptionScheduleCreateParams.Phase.Item.builder().setPrice(c.price()).setQuantity(1L).build();
        var discounted = SubscriptionScheduleCreateParams.Phase.builder().addItem(item)
                .setDefaultPaymentMethod(c.paymentMethod()).addDefaultTaxRate(c.taxRate())
                .addDiscount(SubscriptionScheduleCreateParams.Phase.Discount.builder().setCoupon(c.coupon()).build())
                .setEndDate(c.normalStartsAt()).setProrationBehavior(SubscriptionScheduleCreateParams.Phase.ProrationBehavior.NONE).build();
        var normal = SubscriptionScheduleCreateParams.Phase.builder().addItem(item)
                .setDefaultPaymentMethod(c.paymentMethod()).addDefaultTaxRate(c.taxRate()).setDiscounts(EmptyParam.EMPTY)
                .setIterations(1L).setProrationBehavior(SubscriptionScheduleCreateParams.Phase.ProrationBehavior.NONE).build();
        var b = SubscriptionScheduleCreateParams.builder().setCustomer(c.customer()).setStartDate(c.startsAt())
                .setEndBehavior(SubscriptionScheduleCreateParams.EndBehavior.RELEASE).addPhase(discounted).addPhase(normal);
        Map.copyOf(c.metadata()).forEach(b::putMetadata);
        return b.build();
    }
    SetupFacts createSetup(Setup c, String key) throws StripeException { return setup(Session.create(setupParams(c), options(key))); }
    SetupFacts retrieveSetup(String id) throws StripeException { require(id); return setup(Session.retrieve(id)); }
    SetupIntentFacts retrieveSetupIntent(String id, String expectedCustomer) throws StripeException {
        require(id); require(expectedCustomer);
        return setupIntent(SetupIntent.retrieve(id), expectedCustomer);
    }
    static SetupIntentFacts setupIntent(SetupIntent intent, String expectedCustomer) {
        require(expectedCustomer);
        if (!expectedCustomer.equals(intent.getCustomer())) throw new IllegalStateException("SetupIntent の顧客が一致しません");
        return new SetupIntentFacts(intent.getId(), intent.getCustomer(), intent.getStatus(), intent.getPaymentMethod(), intent.getLivemode());
    }
    ScheduleFacts createSchedule(Schedule c, String key) throws StripeException { return schedule(SubscriptionSchedule.create(scheduleParams(c), options(key))); }
    ScheduleFacts retrieveSchedule(String id) throws StripeException { require(id); return schedule(SubscriptionSchedule.retrieve(id)); }
    private static SetupFacts setup(Session s) { return new SetupFacts(s.getId(), s.getCustomer(), s.getStatus(), s.getSetupIntent(), s.getLivemode(), s.getUrl()); }
    private static ScheduleFacts schedule(SubscriptionSchedule s) { return new ScheduleFacts(s.getId(), s.getCustomer(), s.getStatus(), s.getSubscription(), s.getLivemode(), s.getMetadata() == null ? Map.of() : Map.copyOf(s.getMetadata())); }
    private static RequestOptions options(String key) { require(key); return RequestOptions.builder().setIdempotencyKey(key).build(); }
    private static void require(String s) { if (s == null || s.isBlank()) throw new IllegalArgumentException("必須値が空です"); }
}
