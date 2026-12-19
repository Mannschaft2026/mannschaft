package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import java.time.LocalDateTime;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

/** 手動返金の承認と、同じ外部試行の再送を永続的に結び付ける。 */
@Entity
@Table(name = "escrow_refund_attempts")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class EscrowRefundAttempt extends UuidV7Entity {
    public enum Status { RESERVED, COMPLETED }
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
    private LocalDateTime createdAt;
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @PrePersist
    protected void onCreate() {
        if (status == null) status = Status.RESERVED;
        if (createdAt == null) createdAt = LocalDateTime.now();
        if (updatedAt == null) updatedAt = createdAt;
    }

    public void complete(ConnectChargeService.RefundResult result) {
        if (status != Status.RESERVED || !escrowId.equals(result.escrowId())) {
            throw new IllegalStateException("エスクロー返金試行の状態が不正です");
        }
        resultStatus = result.status();
        refundedAmount = result.refundedAmount();
        residualAmount = result.residualAmount();
        status = Status.COMPLETED;
        updatedAt = LocalDateTime.now();
    }
}
