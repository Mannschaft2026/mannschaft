package com.mannschaft.app.billing;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;

/** 受領した承認と同じ条件・冪等キーだけで初回請求を実行するための耐久記録。 */
@Entity
@Table(name = "billing_handover_first_payment_attempts")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
class BillingHandoverFirstPaymentAttempt extends UuidV7Entity {

    enum Outcome {
        AWAITING_PAYMENT, DECLINED, PAID, EXPIRED
    }

    @Column(name = "approval_id", columnDefinition = "BINARY(16)", nullable = false, unique = true, updatable = false)
    private UUID approvalId;

    @Column(name = "handover_request_id", columnDefinition = "BINARY(16)", nullable = false, updatable = false)
    private UUID handoverRequestId;

    @Column(name = "approved_terms", columnDefinition = "JSON", nullable = false, updatable = false)
    private String approvedTerms;

    @Column(name = "approved_at", nullable = false, updatable = false)
    private Instant approvedAt;

    @Column(name = "old_period_end", nullable = false, updatable = false)
    private Instant oldPeriodEnd;

    @Column(name = "next_period_start", nullable = false, updatable = false)
    private Instant nextPeriodStart;

    @Column(name = "old_cancel_submitted_at")
    private Instant oldCancelSubmittedAt;

    @Column(name = "first_submitted_at")
    private Instant firstSubmittedAt;

    @Column(name = "paid_stripe_invoice_ref", length = 255)
    private String paidStripeInvoiceRef;

    @Column(name = "declined_at")
    private Instant declinedAt;

    @Column(name = "expired_at")
    private Instant expiredAt;

    BillingHandoverFirstPaymentAttempt(UUID approvalId, UUID handoverRequestId, String approvedTerms,
                                      Instant approvedAt, Instant oldPeriodEnd, Instant nextPeriodStart) {
        this.approvalId = Objects.requireNonNull(approvalId);
        this.handoverRequestId = Objects.requireNonNull(handoverRequestId);
        this.approvedTerms = Objects.requireNonNull(approvedTerms);
        this.approvedAt = Objects.requireNonNull(approvedAt);
        this.oldPeriodEnd = Objects.requireNonNull(oldPeriodEnd);
        this.nextPeriodStart = Objects.requireNonNull(nextPeriodStart);
        if (!nextPeriodStart.isAfter(oldPeriodEnd) || !approvedAt.isBefore(deadline())) {
            throw new IllegalArgumentException("引継ぎの初回支払期間が無効です");
        }
    }

    Outcome getOutcome() {
        if (paidStripeInvoiceRef != null) return Outcome.PAID;
        if (declinedAt != null) return Outcome.DECLINED;
        return expiredAt == null ? Outcome.AWAITING_PAYMENT : Outcome.EXPIRED;
    }

    void recordOldCancellationSubmission(Instant now) {
        if (oldCancelSubmittedAt == null) {
            oldCancelSubmittedAt = now;
        }
    }

    /** 送信を許す前に、引継ぎ行のロック下でコミットする。 */
    boolean reserveSubmission(Instant now) {
        if (getOutcome() != Outcome.AWAITING_PAYMENT || now.isBefore(oldPeriodEnd) || !now.isBefore(deadline())) {
            return false;
        }
        if (firstSubmittedAt == null) {
            firstSubmittedAt = now;
        }
        // 冪等キーの最短有効期間内だけ。同じ承認に対する再送はこの時刻を更新しない。
        return now.isBefore(firstSubmittedAt.plus(23, ChronoUnit.HOURS));
    }

    void recordPaid(String stripeInvoiceRef) {
        if (stripeInvoiceRef == null || stripeInvoiceRef.isBlank() || stripeInvoiceRef.length() > 255
                || firstSubmittedAt == null || getOutcome() != Outcome.AWAITING_PAYMENT) {
            throw new IllegalStateException("照合済みの初回Stripe請求書が必要です");
        }
        paidStripeInvoiceRef = stripeInvoiceRef;
    }

    void applyDefiniteOutcome(Outcome result, Instant now) {
        var current = getOutcome();
        if (current == result) {
            return;
        }
        if (current != Outcome.AWAITING_PAYMENT || (result != Outcome.DECLINED && result != Outcome.EXPIRED)) {
            throw new IllegalStateException("照合済みの初回支払結果は変更できません");
        }
        if (result == Outcome.EXPIRED && now.isBefore(deadline())) {
            throw new IllegalStateException("初回支払をこの結果で確定できません");
        }
        if (result == Outcome.DECLINED) {
            declinedAt = now;
        } else {
            expiredAt = now;
        }
    }

    Instant deadline() {
        Instant graceEnd = oldPeriodEnd.plus(7, ChronoUnit.DAYS);
        return graceEnd.isBefore(nextPeriodStart) ? graceEnd : nextPeriodStart;
    }
}
