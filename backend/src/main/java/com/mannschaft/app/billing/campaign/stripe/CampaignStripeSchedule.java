package com.mannschaft.app.billing.campaign.stripe;

import com.stripe.exception.StripeException;
import com.stripe.model.SubscriptionSchedule;
import com.stripe.model.SetupIntent;
import com.stripe.model.checkout.Session;
import com.stripe.net.RequestOptions;
import com.stripe.param.SubscriptionScheduleCreateParams;
import com.stripe.param.SubscriptionScheduleCancelParams;
import com.stripe.param.checkout.SessionCreateParams;
import com.stripe.param.common.EmptyParam;
import java.util.Map;
import org.springframework.stereotype.Component;

/** 外部決済の setup と将来 schedule の限定的な入口。呼び出し側が本人同意と対象を検証する。 */
@Component
public final class CampaignStripeSchedule {
    public record Setup(String customer, String successUrl, String cancelUrl, long expiresAt, Map<String, String> metadata) {}
    public record Schedule(String customer, String paymentMethod, String price, String taxRate, String coupon,
                    long startsAt, long normalStartsAt, Map<String, String> metadata) {}
    public record SetupFacts(String id, String customer, String status, String setupIntent, Boolean live, String url) {}
    public record SetupIntentFacts(String id, String customer, String status, String paymentMethod, Boolean live) {}
    public record ScheduleFacts(String id, String customer, String status, String subscription, Boolean live,
                         Map<String, String> metadata) {}

    static SessionCreateParams setupParams(Setup c) {
        require(c.customer()); require(c.successUrl()); require(c.cancelUrl());
        if (c.expiresAt() <= 0) throw new IllegalArgumentException("期限が不正");
        var b = SessionCreateParams.builder().setMode(SessionCreateParams.Mode.SETUP).setCustomer(c.customer())
                .addPaymentMethodType(SessionCreateParams.PaymentMethodType.CARD)
                .setSuccessUrl(c.successUrl()).setCancelUrl(c.cancelUrl()).setExpiresAt(c.expiresAt());
        var intent = SessionCreateParams.SetupIntentData.builder();
        Map.copyOf(c.metadata()).forEach((k, v) -> { b.putMetadata(k, v); intent.putMetadata(k, v); });
        return b.setSetupIntentData(intent.build()).build();
    }

    static SubscriptionScheduleCreateParams scheduleParams(Schedule c) {
        require(c.customer()); require(c.paymentMethod()); require(c.price()); require(c.taxRate());
        if (c.startsAt() <= 0 || c.normalStartsAt() < c.startsAt()
                || (c.coupon() != null && c.normalStartsAt() == c.startsAt())) throw new IllegalArgumentException("期間が不正");
        var item = SubscriptionScheduleCreateParams.Phase.Item.builder().setPrice(c.price()).setQuantity(1L).build();
        var normal = SubscriptionScheduleCreateParams.Phase.builder().addItem(item)
                .setDefaultPaymentMethod(c.paymentMethod()).addDefaultTaxRate(c.taxRate()).setDiscounts(EmptyParam.EMPTY)
                .setIterations(1L).setProrationBehavior(SubscriptionScheduleCreateParams.Phase.ProrationBehavior.NONE).build();
        var b = SubscriptionScheduleCreateParams.builder().setCustomer(c.customer()).setStartDate(c.startsAt())
                .setEndBehavior(SubscriptionScheduleCreateParams.EndBehavior.RELEASE);
        if (c.coupon() != null && c.normalStartsAt() > c.startsAt()) {
            b.addPhase(SubscriptionScheduleCreateParams.Phase.builder().addItem(item)
                    .setDefaultPaymentMethod(c.paymentMethod()).addDefaultTaxRate(c.taxRate())
                    .addDiscount(SubscriptionScheduleCreateParams.Phase.Discount.builder().setCoupon(c.coupon()).build())
                    .setEndDate(c.normalStartsAt()).setProrationBehavior(SubscriptionScheduleCreateParams.Phase.ProrationBehavior.NONE)
                    .build());
        }
        b.addPhase(normal);
        Map.copyOf(c.metadata()).forEach(b::putMetadata);
        return b.build();
    }
    public SetupFacts createSetup(Setup c, String key) throws StripeException { return setup(Session.create(setupParams(c), options(key))); }
    public SetupFacts retrieveSetup(String id) throws StripeException { require(id); return setup(Session.retrieve(id)); }
    public SetupIntentFacts retrieveSetupIntent(String id, String expectedCustomer) throws StripeException {
        require(id); require(expectedCustomer);
        return setupIntent(SetupIntent.retrieve(id), expectedCustomer);
    }
    static SetupIntentFacts setupIntent(SetupIntent intent, String expectedCustomer) {
        require(expectedCustomer);
        if (!expectedCustomer.equals(intent.getCustomer())) throw new IllegalStateException("SetupIntent の顧客が一致しません");
        return new SetupIntentFacts(intent.getId(), intent.getCustomer(), intent.getStatus(), intent.getPaymentMethod(), intent.getLivemode());
    }
    public ScheduleFacts createSchedule(Schedule c, String key) throws StripeException { return schedule(SubscriptionSchedule.create(scheduleParams(c), options(key))); }
    public ScheduleFacts retrieveSchedule(String id) throws StripeException { require(id); return schedule(SubscriptionSchedule.retrieve(id)); }
    /** 退会確定時は開始済みも含めて即時停止し、実物を確認する。 */
    public ScheduleFacts cancelForPurge(String id, String customer, String key) throws StripeException {
        require(id); require(customer); require(key);
        SubscriptionSchedule current = SubscriptionSchedule.retrieve(id);
        if (!customer.equals(current.getCustomer())) throw new IllegalStateException("顧客が一致しません");
        if ("canceled".equals(current.getStatus())) return schedule(current);
        if (!"not_started".equals(current.getStatus()) && !"active".equals(current.getStatus())) {
            throw new IllegalStateException("スケジュールの状態を照合できません");
        }
        SubscriptionSchedule result = current.cancel(SubscriptionScheduleCancelParams.builder()
                .setInvoiceNow(false).setProrate(false).build(), options(key));
        if (!customer.equals(result.getCustomer()) || !"canceled".equals(result.getStatus())) {
            throw new IllegalStateException("解約を確認できません");
        }
        return schedule(result);
    }
    /** 開始境界に近い場合や開始済みの場合は通常の契約照合へ委ねる。 */
    public ScheduleFacts cancelPendingSchedule(String id, String customer, java.time.Instant cutoff, String key)
            throws StripeException {
        require(id); require(customer); require(key);
        if (!java.time.Instant.now().plusSeconds(300).isBefore(cutoff)) throw new IllegalStateException("開始境界に近いため照合が必要です");
        SubscriptionSchedule s = SubscriptionSchedule.retrieve(id);
        if (!customer.equals(s.getCustomer()) || !"not_started".equals(s.getStatus())
                || s.getPhases() == null || s.getPhases().isEmpty()
                || s.getPhases().get(0).getStartDate() == null
                || s.getPhases().get(0).getStartDate() != cutoff.getEpochSecond()) {
            throw new IllegalStateException("スケジュールの対象または状態が一致しません");
        }
        if (!java.time.Instant.now().plusSeconds(300).isBefore(cutoff)) throw new IllegalStateException("開始境界に近いため照合が必要です");
        SubscriptionSchedule result = s.cancel(SubscriptionScheduleCancelParams.builder()
                .setInvoiceNow(false).setProrate(false).build(), options(key));
        if (!"canceled".equals(result.getStatus()) || !customer.equals(result.getCustomer())) {
            throw new IllegalStateException("スケジュール解約を確認できません");
        }
        return schedule(result);
    }
    private static SetupFacts setup(Session s) { return new SetupFacts(s.getId(), s.getCustomer(), s.getStatus(), s.getSetupIntent(), s.getLivemode(), s.getUrl()); }
    private static ScheduleFacts schedule(SubscriptionSchedule s) { return new ScheduleFacts(s.getId(), s.getCustomer(), s.getStatus(), s.getSubscription(), s.getLivemode(), s.getMetadata() == null ? Map.of() : Map.copyOf(s.getMetadata())); }
    private static RequestOptions options(String key) { require(key); return RequestOptions.builder().setIdempotencyKey(key).build(); }
    private static void require(String s) { if (s == null || s.isBlank()) throw new IllegalArgumentException("必須値が空です"); }
}
