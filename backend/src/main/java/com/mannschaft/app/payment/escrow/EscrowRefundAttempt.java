package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/** 読取り互換先行。返金試行の書込み経路は次段階で追加する。 */
@Entity
@Table(name = "escrow_refund_attempts")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class EscrowRefundAttempt extends UuidV7Entity {
    public enum Status { RESERVED, COMPLETED }
    public enum PayerDispatchStage { READY, REVERSAL_DISPATCHED, REVERSAL_VERIFIED, REFUND_DISPATCHED }

    @Column(name = "approval_id", nullable = false, unique = true, columnDefinition = "BINARY(16)")
    private UUID approvalId;
    @Column(name = "escrow_id", nullable = false, columnDefinition = "BINARY(16)")
    private UUID escrowId;
    @Column(name = "actor_user_id", nullable = false)
    private Long actorUserId;
    @Column(name = "session_hash", nullable = false, length = 64)
    private String sessionHash;
    @Column(name = "binding_hash", nullable = false, length = 64)
    private String bindingHash;
    @Column(name = "identity_hash", nullable = false, length = 64)
    private String identityHash;
    @Column(name = "operation", nullable = false, length = 32)
    private String operation;
    @Column(name = "currency", length = 3)
    private String currency;
    @Column(name = "stripe_refund_amount")
    private Long stripeRefundAmount;
    @Column(name = "requested_amount")
    private Long requestedAmount;
    @Enumerated(EnumType.STRING)
    @Column(name = "fee_bearer", nullable = false, length = 8)
    private FeeBearer feeBearer;
    @Enumerated(EnumType.STRING)
    @Column(name = "payer_dispatch_stage", length = 24, insertable = false, updatable = false)
    private PayerDispatchStage payerDispatchStage;
    @Column(name = "stripe_transfer_reversal_id", length = 100, insertable = false, updatable = false)
    private String stripeTransferReversalId;
    @Column(name = "reason", length = 32)
    private String reason;
    @Column(name = "reason_detail", length = 500)
    private String reasonDetail;
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private Status status;
    @Enumerated(EnumType.STRING)
    @Column(name = "result_status", length = 20)
    private EscrowStatus resultStatus;
    @Column(name = "refunded_amount")
    private Long refundedAmount;
    @Column(name = "residual_amount")
    private Long residualAmount;
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

}
