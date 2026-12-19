package com.mannschaft.app.payment.stripe;

import com.stripe.exception.StripeException;
import com.stripe.model.Price;
import com.stripe.model.Subscription;
import com.stripe.model.SubscriptionItem;
import com.stripe.net.RequestOptions;
import com.stripe.param.SubscriptionUpdateParams;
import java.time.Clock;
import java.util.Objects;

/** 署名入金と durable claim を確認済みの呼出元専用。契約反映や返金は行わない。 */
final class StripePaidPlanSwitch {
    enum Outcome { SWITCHED, IMPOSSIBLE, UNKNOWN }
    record Command(String operation, String subscription, String customer, String oldPrice, String newPrice,
                   long quantity, long periodStart, long periodEnd, String idempotencyKey) { }
    interface StripeIo {
        Subscription retrieveSubscription(String id) throws StripeException;
        Price retrievePrice(String id) throws StripeException;
        void update(String id, SubscriptionUpdateParams params, String key) throws StripeException;
    }
    static final class Sdk implements StripeIo {
        public Subscription retrieveSubscription(String id) throws StripeException { return Subscription.retrieve(id); }
        public Price retrievePrice(String id) throws StripeException { return Price.retrieve(id); }
        public void update(String id, SubscriptionUpdateParams params, String key) throws StripeException {
            Subscription.retrieve(id).update(params, RequestOptions.builder().setIdempotencyKey(key).build());
        }
    }
    private final StripeIo stripe;
    private final Clock clock;
    StripePaidPlanSwitch(StripeIo stripe, Clock clock) { this.stripe = Objects.requireNonNull(stripe); this.clock = Objects.requireNonNull(clock); }

    /** firstAttempt は当該操作が一度も送信されていないと durable claim で証明した時だけ true。 */
    Outcome apply(Command command, boolean firstAttempt) {
        if (!valid(command)) return Outcome.UNKNOWN;
        try {
            Subscription before = stripe.retrieveSubscription(command.subscription());
            if (!sameOwner(command, before)) return Outcome.UNKNOWN;
            if (confirmed(command, before)) return Outcome.SWITCHED;
            SubscriptionItem old = soleItem(before);
            if (old == null || old.getPrice() == null || !command.oldPrice().equals(old.getPrice().getId())
                    || !Objects.equals(old.getQuantity(), command.quantity())) return Outcome.UNKNOWN;
            if ("canceled".equals(before.getStatus()) || "incomplete_expired".equals(before.getStatus())) {
                return firstAttempt ? Outcome.IMPOSSIBLE : Outcome.UNKNOWN;
            }
            if (!firstAttempt || !"active".equals(before.getStatus()) || Boolean.TRUE.equals(before.getCancelAtPeriodEnd())
                    || before.getSchedule() != null || before.getPendingUpdate() != null
                    || !Objects.equals(before.getCurrentPeriodStart(), command.periodStart())
                    || !Objects.equals(before.getCurrentPeriodEnd(), command.periodEnd())
                    || clock.instant().getEpochSecond() >= command.periodEnd() || !monthly(old.getPrice())) return Outcome.UNKNOWN;
            Price target = stripe.retrievePrice(command.newPrice());
            if (target == null || !command.newPrice().equals(target.getId()) || !monthly(target)
                    || !Boolean.TRUE.equals(target.getActive()) || old.getPrice().getCurrency() == null
                    || !old.getPrice().getCurrency().equalsIgnoreCase(target.getCurrency())) return Outcome.UNKNOWN;
            var item = SubscriptionUpdateParams.Item.builder().setId(old.getId()).setPrice(command.newPrice())
                    .setQuantity(command.quantity()).build();
            var params = SubscriptionUpdateParams.builder().addItem(item)
                    .setProrationBehavior(SubscriptionUpdateParams.ProrationBehavior.NONE)
                    .setBillingCycleAnchor(SubscriptionUpdateParams.BillingCycleAnchor.UNCHANGED)
                    .putMetadata("billingOperationId", command.operation()).build();
            stripe.update(command.subscription(), params, command.idempotencyKey());
            return confirmed(command, stripe.retrieveSubscription(command.subscription())) ? Outcome.SWITCHED : Outcome.UNKNOWN;
        } catch (StripeException | RuntimeException e) {
            return Outcome.UNKNOWN;
        }
    }
    private static boolean valid(Command c) {
        return c != null && nonblank(c.operation()) && nonblank(c.subscription()) && nonblank(c.customer())
                && nonblank(c.oldPrice()) && nonblank(c.newPrice()) && !c.oldPrice().equals(c.newPrice())
                && ("billing-plan-switch:" + c.operation()).equals(c.idempotencyKey()) && c.quantity() > 0 && c.periodStart() > 0 && c.periodEnd() > c.periodStart();
    }
    private static boolean nonblank(String s) { return s != null && !s.isBlank(); }
    private static boolean sameOwner(Command c, Subscription s) {
        return s != null && c.subscription().equals(s.getId()) && c.customer().equals(s.getCustomer());
    }
    private static boolean monthly(Price p) {
        return p != null && p.getRecurring() != null && "month".equals(p.getRecurring().getInterval())
                && Objects.equals(p.getRecurring().getIntervalCount(), 1L);
    }
    private static SubscriptionItem soleItem(Subscription s) {
        return s.getItems() == null || !Boolean.FALSE.equals(s.getItems().getHasMore())
                || s.getItems().getData() == null || s.getItems().getData().size() != 1
                ? null : s.getItems().getData().get(0);
    }
    private static boolean confirmed(Command c, Subscription s) {
        if (!sameOwner(c, s) || !"active".equals(s.getStatus()) || s.getMetadata() == null
                || !c.operation().equals(s.getMetadata().get("billingOperationId"))
                || !Objects.equals(s.getCurrentPeriodStart(), c.periodStart())
                || !Objects.equals(s.getCurrentPeriodEnd(), c.periodEnd())) return false;
        var item = soleItem(s);
        return item != null && item.getPrice() != null && c.newPrice().equals(item.getPrice().getId())
                && Objects.equals(item.getQuantity(), c.quantity()) && monthly(item.getPrice());
    }
}
