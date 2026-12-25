package com.mannschaft.app.billing.api;

/** Checkout と将来の継続契約を一つの試行として追跡する。 */
enum BillingCheckoutAttemptStatus {
    RESERVED, CHECKOUT_READY, INITIAL_VERIFIED, SCHEDULE_CREATING, SCHEDULED, ACTIVE, RECONCILIATION_REQUIRED
}
