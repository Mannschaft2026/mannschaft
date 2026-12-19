package com.mannschaft.app.payment.entity;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.time.LocalDateTime;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/** 読取り互換先行。返金試行の書込み経路は次段階で追加する。 */
@Entity
@Table(name = "member_refund_attempts")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class MemberRefundAttemptEntity extends UuidV7Entity {
    public enum Status { RESERVED, SENDING, SUBMITTED, SUCCEEDED, FAILED }

    @Column(name = "approval_id", nullable = false, unique = true, columnDefinition = "BINARY(16)")
    private UUID approvalId;
    @Column(name = "member_payment_id", nullable = false)
    private Long memberPaymentId;
    @Column(name = "payment_item_id", nullable = false)
    private Long paymentItemId;
    @Column(name = "actor_user_id", nullable = false)
    private Long actorUserId;
    @Column(name = "session_hash", nullable = false, length = 64)
    private String sessionHash;
    @Column(name = "binding_hash", nullable = false, length = 64)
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
    private LocalDateTime createdAt;
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

}
