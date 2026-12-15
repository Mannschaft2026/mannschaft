package com.mannschaft.app.billing;

/** 未確定アップグレードの取消の利用者向け決着。支払い成立は既存 webhook が反映する。 */
public enum BillingPlanChangeCancellationStatus {
    PROCESSING,
    CANCELLED,
    PAID,
    EXPIRED,
    RETRY_REQUIRED
}
