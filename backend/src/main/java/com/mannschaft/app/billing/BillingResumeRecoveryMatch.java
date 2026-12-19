package com.mannschaft.app.billing;

import java.util.Objects;
import java.util.UUID;

/** Stripe の一回の読取結果を既存撤回予約と照合する純粋な判定。 */
final class BillingResumeRecoveryMatch {
    private BillingResumeRecoveryMatch() { }

    static boolean matches(Long reservedActor, String reservedHash, UUID reservedOperation, String reservedSubscription,
                           Long actor, String requestHash, UUID observedOperation, String observedSubscription,
                           Boolean cancelAtPeriodEnd, Long periodEnd) {
        return reservedActor != null && reservedHash != null && !reservedHash.isBlank()
                && !reservedHash.equals("0".repeat(64)) && reservedOperation != null
                && reservedSubscription != null && !reservedSubscription.isBlank()
                && Objects.equals(reservedActor, actor) && Objects.equals(reservedHash, requestHash)
                && Objects.equals(reservedOperation, observedOperation)
                && Objects.equals(reservedSubscription, observedSubscription)
                && Boolean.FALSE.equals(cancelAtPeriodEnd) && periodEnd != null && periodEnd > 0;
    }
}
