package com.mannschaft.app.payment.service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

/** Stripe の同一キー保持期間を安全側に見積もり、不明な古い試行の再起票を防ぐ。 */
final class MemberPaymentRetryWindow {
    private MemberPaymentRetryWindow() { }

    static boolean permits(boolean hasEscrow, Instant started, Instant now) {
        if (hasEscrow) return true;
        return started != null && now != null && !started.isAfter(now) && started.isAfter(now.minus(23, ChronoUnit.HOURS));
    }
}
