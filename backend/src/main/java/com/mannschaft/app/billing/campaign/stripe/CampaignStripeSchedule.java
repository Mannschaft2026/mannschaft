package com.mannschaft.app.billing.campaign.stripe;

import com.stripe.exception.StripeException;
import com.stripe.model.SubscriptionSchedule;
import com.stripe.model.Subscription;
import com.stripe.model.SetupIntent;
import com.stripe.model.checkout.Session;
import com.stripe.net.RequestOptions;
import com.stripe.param.SubscriptionScheduleCreateParams;
import com.stripe.param.SubscriptionScheduleUpdateParams;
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

    /** 開始済み schedule の現在フェーズを当期末で終了し、期末に subscription を停止する。 */
    public ScheduleFacts stopActiveAtPeriodEnd(String id, String customer, String campaignKey, String key)
            throws StripeException {
        require(id); require(customer); require(campaignKey); require(key);
        SubscriptionSchedule s = SubscriptionSchedule.retrieve(id);
        if (!"active".equals(s.getStatus()) || !customer.equals(s.getCustomer())
                || s.getMetadata() == null || !campaignKey.equals(s.getMetadata().get("campaignOperation"))
                || s.getSubscription() == null || s.getCurrentPhase() == null || s.getPhases() == null) {
            throw new IllegalStateException("開始済みスケジュールを照合できません");
        }
        Subscription sub = Subscription.retrieve(s.getSubscription());
        if (!"active".equals(sub.getStatus()) || !customer.equals(sub.getCustomer()) || !id.equals(sub.getSchedule())
                || !java.util.Objects.equals(s.getLivemode(), sub.getLivemode())
                || sub.getCurrentPeriodStart() == null || sub.getCurrentPeriodEnd() == null
                || sub.getCurrentPeriodEnd() <= sub.getCurrentPeriodStart()) {
            throw new IllegalStateException("開始済みサブスクリプションを照合できません");
        }
        var current = s.getPhases().stream()
                .filter(p -> java.util.Objects.equals(p.getStartDate(), s.getCurrentPhase().getStartDate())
                        && java.util.Objects.equals(p.getEndDate(), s.getCurrentPhase().getEndDate()))
                .toList();
        if (current.size() != 1) throw new IllegalStateException("現在フェーズが一意ではありません");
        var phase = current.get(0);
        if (phase.getStartDate() > sub.getCurrentPeriodStart() || phase.getEndDate() < sub.getCurrentPeriodEnd()
                || phase.getItems() == null || phase.getItems().size() != 1
                || phase.getDefaultPaymentMethod() == null || phase.getDefaultTaxRates() == null
                || phase.getDefaultTaxRates().isEmpty() || phase.getTrialEnd() != null
                || phase.getTransferData() != null || phase.getOnBehalfOf() != null
                || phase.getApplicationFeePercent() != null || phase.getBillingThresholds() != null
                || phase.getInvoiceSettings() != null || phase.getDescription() != null
                || (phase.getAutomaticTax() != null && Boolean.TRUE.equals(phase.getAutomaticTax().getEnabled()))
                || (phase.getCollectionMethod() != null && !"charge_automatically".equals(phase.getCollectionMethod()))
                || (phase.getBillingCycleAnchor() != null && !"automatic".equals(phase.getBillingCycleAnchor()))
                || (phase.getCoupon() != null && (phase.getDiscounts() == null || phase.getDiscounts().isEmpty()))
                || (phase.getAddInvoiceItems() != null && !phase.getAddInvoiceItems().isEmpty())
                || (phase.getMetadata() != null && !phase.getMetadata().isEmpty())) {
            throw new IllegalStateException("未対応のフェーズです");
        }
        var item = phase.getItems().get(0);
        if (item.getPrice() == null || item.getQuantity() == null || item.getQuantity() != 1L
                || item.getBillingThresholds() != null || (item.getTaxRates() != null && !item.getTaxRates().isEmpty())
                || (item.getDiscounts() != null && !item.getDiscounts().isEmpty())
                || (item.getMetadata() != null && !item.getMetadata().isEmpty())) throw new IllegalStateException("未対応の明細です");
        var itemParams = SubscriptionScheduleUpdateParams.Phase.Item.builder()
                .setPrice(item.getPrice()).setQuantity(item.getQuantity()).build();
        var phaseParams = SubscriptionScheduleUpdateParams.Phase.builder().setStartDate(phase.getStartDate())
                .setEndDate(sub.getCurrentPeriodEnd()).setDefaultPaymentMethod(phase.getDefaultPaymentMethod())
                .setCollectionMethod(SubscriptionScheduleUpdateParams.Phase.CollectionMethod.CHARGE_AUTOMATICALLY)
                .setProrationBehavior(SubscriptionScheduleUpdateParams.Phase.ProrationBehavior.NONE).addItem(itemParams);
        for (var rate : phase.getDefaultTaxRates()) phaseParams.addDefaultTaxRate(rate.getId());
        var discounts = phase.getDiscounts();
        if (discounts == null || discounts.isEmpty()) phaseParams.setDiscounts(EmptyParam.EMPTY);
        else {
            if (discounts.size() != 1) throw new IllegalStateException("未対応の割引です");
            var d = discounts.get(0);
            var db = SubscriptionScheduleUpdateParams.Phase.Discount.builder();
            if (d.getDiscount() != null) db.setDiscount(d.getDiscount());
            else if (d.getCoupon() != null) db.setCoupon(d.getCoupon());
            else throw new IllegalStateException("割引を保持できません");
            if (d.getPromotionCode() != null) throw new IllegalStateException("未対応の割引コードです");
            phaseParams.addDiscount(db.build());
        }
        var params = SubscriptionScheduleUpdateParams.builder()
                .setEndBehavior(SubscriptionScheduleUpdateParams.EndBehavior.CANCEL)
                .setProrationBehavior(SubscriptionScheduleUpdateParams.ProrationBehavior.NONE)
                .addPhase(phaseParams.build()).build();
        s.update(params, options(key));
        SubscriptionSchedule confirmed = SubscriptionSchedule.retrieve(id);
        if (!"active".equals(confirmed.getStatus()) || !"cancel".equals(confirmed.getEndBehavior())
                || !customer.equals(confirmed.getCustomer()) || !sub.getId().equals(confirmed.getSubscription())
                || confirmed.getMetadata() == null || !campaignKey.equals(confirmed.getMetadata().get("campaignOperation"))
                || confirmed.getCurrentPhase() == null
                || !sub.getCurrentPeriodEnd().equals(confirmed.getCurrentPhase().getEndDate())
                || confirmed.getPhases() == null || confirmed.getPhases().size() != 1
                || !samePhaseTerms(phase, confirmed.getPhases().get(0))) {
            throw new IllegalStateException("期末停止を確認できません");
        }
        return schedule(confirmed);
    }

    static boolean samePhaseTerms(SubscriptionSchedule.Phase before, SubscriptionSchedule.Phase after) {
        if (!java.util.Objects.equals(before.getStartDate(), after.getStartDate())
                || !java.util.Objects.equals(before.getDefaultPaymentMethod(), after.getDefaultPaymentMethod())
                || after.getItems() == null || after.getItems().size() != 1
                || !java.util.Objects.equals(before.getItems().get(0).getPrice(), after.getItems().get(0).getPrice())
                || !java.util.Objects.equals(before.getItems().get(0).getQuantity(), after.getItems().get(0).getQuantity())
                || after.getDefaultTaxRates() == null) return false;
        var beforeTax = before.getDefaultTaxRates().stream().map(com.stripe.model.TaxRate::getId).sorted().toList();
        var afterTax = after.getDefaultTaxRates().stream().map(com.stripe.model.TaxRate::getId).sorted().toList();
        if (!beforeTax.equals(afterTax)) return false;
        var oldDiscount = before.getDiscounts() == null ? java.util.List.<SubscriptionSchedule.Phase.Discount>of() : before.getDiscounts();
        var newDiscount = after.getDiscounts() == null ? java.util.List.<SubscriptionSchedule.Phase.Discount>of() : after.getDiscounts();
        if (oldDiscount.size() != newDiscount.size()) return false;
        if (oldDiscount.isEmpty()) return true;
        var oldOne = oldDiscount.get(0); var newOne = newDiscount.get(0);
        return java.util.Objects.equals(oldOne.getCoupon(), newOne.getCoupon())
                && java.util.Objects.equals(oldOne.getDiscount(), newOne.getDiscount())
                && java.util.Objects.equals(oldOne.getPromotionCode(), newOne.getPromotionCode());
    }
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
