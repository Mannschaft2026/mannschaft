package com.mannschaft.app.payment.entity;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

/** Stripe に送る前に永続化する会費返金の承認済み試行。 */
@Entity
@Table(name = "member_refund_attempts")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class MemberRefundAttemptEntity extends UuidV7Entity {
    public enum Status { RESERVED, SENDING, SUBMITTED, SUCCEEDED, FAILED }

    @Column(name = "approval_id", nullable = false, unique = true, columnDefinition = "BINARY(16)")
    private UUID approvalId;
    @Column(name = "member_payment_id", nullable = false)
    private Long memberPaymentId;
    @Column(name = "payment_item_id", nullable = false)
    private Long paymentItemId;
    @Column(name = "actor_user_id")
    private Long actorUserId;
    @Column(name = "session_hash", length = 64)
    private String sessionHash;
    @Column(name = "binding_hash", length = 64)
    private String bindingHash;
    @Column(name = "stripe_payment_intent_id", nullable = false, length = 100)
    private String stripePaymentIntentId;
    @Column(name = "stripe_charge_id", nullable = false, length = 100)
    private String stripeChargeId;
    @Column(name = "stripe_transfer_id", length = 100)
    private String stripeTransferId;
    @Column(name = "amount_minor", nullable = false)
    private Long amountMinor;
    @Column(name = "captured_minor", nullable = false)
    private Long capturedMinor;
    @Column(name = "refunded_minor", nullable = false)
    private Long refundedMinor;
    @Column(name = "currency", nullable = false, length = 3)
    private String currency;
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private Status status;
    @Column(name = "stripe_refund_id", length = 100)
    private String stripeRefundId;
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @PrePersist
    protected void onCreate() {
        if (status == null) status = Status.RESERVED;
        if (createdAt == null) createdAt = Instant.now();
        if (updatedAt == null) updatedAt = createdAt;
    }

    /** 初回送信前の再照合完了を commit し、送信結果不明から同じキーで復旧する。 */
    public void markSending() {
        if (status != Status.RESERVED) throw new IllegalStateException("返金試行の状態が不正です");
        status = Status.SENDING;
        updatedAt = Instant.now();
    }

    /** Stripe 正本で同じ返金が確定した場合のみ、試行を確定する。 */
    public void markSucceeded() {
        if (status != Status.SUBMITTED) throw new IllegalStateException("返金試行の状態が不正です");
        status = Status.SUCCEEDED;
        eraseConfirmedIdentity();
        updatedAt = Instant.now();
    }

    /** Stripe 正本で失敗・取消が確定した場合だけ新しい返金試行を許す。 */
    public void markFailed() {
        if (status != Status.SUBMITTED) throw new IllegalStateException("返金試行の状態が不正です");
        status = Status.FAILED;
        eraseConfirmedIdentity();
        updatedAt = Instant.now();
    }

    /** 外部サービスの確定遷移後、既存の終端行を含めて短命な本人確認情報を消去する。 */
    public void eraseConfirmedIdentity() {
        if (status != Status.SUCCEEDED && status != Status.FAILED) {
            throw new IllegalStateException("未確定の返金試行は匿名化できません");
        }
        sessionHash = null;
        bindingHash = null;
        if (status == Status.FAILED) actorUserId = null;
    }

    /** Stripe の受付結果は pending を確定済みとしない。 */
    public void recordSubmitted(String refundId) {
        if (status != Status.SENDING || refundId == null || refundId.isBlank()) {
            throw new IllegalStateException("返金試行の状態または返金IDが不正です");
        }
        stripeRefundId = refundId;
        status = Status.SUBMITTED;
        updatedAt = Instant.now();
    }
}
