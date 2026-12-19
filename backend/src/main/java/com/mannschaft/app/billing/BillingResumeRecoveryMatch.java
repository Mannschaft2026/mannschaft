package com.mannschaft.app.billing;

import java.util.Objects;
import java.util.UUID;

/** Stripe の一回の読取結果を既存撤回予約と照合する純粋な判定。 */
final class BillingResumeRecoveryMatch {
    private BillingResumeRecoveryMatch() { }

    static boolean matches(Long reservedActor, String reservedHash, UUID reservedOperation, String reservedSubscription,
                           Long actor, String requestHash, UUID observedOperation, String observedSubscription,
                           Boolean cancelAtPeriodEnd, Long periodEnd) {
        return hasReservedApproval(reservedActor, reservedHash) && reservedOperation != null
                && reservedSubscription != null && !reservedSubscription.isBlank()
                && Objects.equals(reservedActor, actor) && Objects.equals(reservedHash, requestHash)
                && Objects.equals(reservedOperation, observedOperation)
                && Objects.equals(reservedSubscription, observedSubscription)
                && Boolean.FALSE.equals(cancelAtPeriodEnd) && periodEnd != null && periodEnd > 0;
    }
    static boolean hasReservedApproval(Long actor, String requestHash) {
        return actor != null && requestHash != null && !requestHash.isBlank() && !requestHash.equals("0".repeat(64));
    }

    /** Stripe 読取後の同一予約は MySQL ロック下で再照合する。 */
    static boolean lockedMatches(UUID expectedOperation, Long observedVersion, Long actor, String requestHash,
                                 UUID pointerOperation, Long lockedVersion, Long lockedActor, String lockedHash,
                                 BillingOperationStatus status) {
        return expectedOperation != null && observedVersion != null && hasReservedApproval(actor, requestHash)
                && Objects.equals(expectedOperation, pointerOperation) && Objects.equals(observedVersion, lockedVersion)
                && Objects.equals(actor, lockedActor) && Objects.equals(requestHash, lockedHash)
                && status == BillingOperationStatus.RECONCILIATION_REQUIRED;
    }

}
