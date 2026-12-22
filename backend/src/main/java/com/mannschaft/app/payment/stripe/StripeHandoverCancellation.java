package com.mannschaft.app.payment.stripe;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.PaymentErrorCode;
import com.stripe.exception.StripeException;
import com.stripe.model.Subscription;
import com.stripe.net.RequestOptions;
import com.stripe.param.SubscriptionUpdateParams;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** 専用顧客への引継ぎは、承認した旧期末をStripeにも明示する。 */
@Service
public class StripeHandoverCancellation {

    public enum State { NOT_SCHEDULED, SCHEDULED, ENDED, DIFFERENT_PERIOD }

    public State inspect(String subscriptionId, Instant approvedEnd) {
        try {
            return observe(Subscription.retrieve(subscriptionId), subscriptionId, approvedEnd);
        } catch (StripeException e) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    public State schedule(String subscriptionId, Instant approvedEnd, UUID handoverId) {
        try {
            var subscription = Subscription.retrieve(subscriptionId);
            var state = observe(subscription, subscriptionId, approvedEnd);
            if (state != State.NOT_SCHEDULED) return state;

            // Stripeにも絶対時刻を渡し、期末をまたいで到着した更新が翌月の解約を予約しないようにする。
            var params = SubscriptionUpdateParams.builder().setCancelAt(approvedEnd.getEpochSecond()).build();
            var options = RequestOptions.builder().setIdempotencyKey(
                    "billing-handover-old-end-" + handoverId).build();
            return observe(subscription.update(params, options), subscriptionId, approvedEnd);
        } catch (StripeException e) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, e);
        }
    }

    static State observe(Subscription subscription, String subscriptionId, Instant approvedEnd) {
        long expected = approvedEnd.getEpochSecond();
        if (!subscriptionId.equals(subscription.getId()) || !Objects.equals(subscription.getCurrentPeriodEnd(), expected)) {
            return State.DIFFERENT_PERIOD;
        }
        if ("canceled".equals(subscription.getStatus())) {
            return Objects.equals(subscription.getEndedAt(), expected) ? State.ENDED : State.DIFFERENT_PERIOD;
        }
        if (!"active".equals(subscription.getStatus())) return State.DIFFERENT_PERIOD;
        if (subscription.getCancelAt() != null) {
            return Objects.equals(subscription.getCancelAt(), expected) ? State.SCHEDULED : State.DIFFERENT_PERIOD;
        }
        return Boolean.TRUE.equals(subscription.getCancelAtPeriodEnd()) ? State.SCHEDULED : State.NOT_SCHEDULED;
    }
}
