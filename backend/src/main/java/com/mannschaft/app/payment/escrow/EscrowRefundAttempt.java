package com.mannschaft.app.payment.escrow;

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

/** 手動返金の承認と、同じ外部試行の再送を永続的に結び付ける。 */
@Entity
@Table(name = "escrow_refund_attempts")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class EscrowRefundAttempt extends UuidV7Entity {
    public enum Status { RESERVED, COMPLETED }
    public enum PayerDispatchStage { READY, REVERSAL_DISPATCHED, REVERSAL_VERIFIED, REFUND_DISPATCHED }

    @Column(name = "approval_id", nullable = false, unique = true, columnDefinition = "BINARY(16)")
    private UUID approvalId;
    @Column(name = "escrow_id", nullable = false, columnDefinition = "BINARY(16)")
    private UUID escrowId;
    @Column(name = "actor_user_id")
    private Long actorUserId;
    /** 旧行を段階移行する間の列。新規試行にセッションは保存しない。 */
    @Column(name = "session_hash", length = 64)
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
    @Column(name = "stripe_payment_intent_id", length = 100)
    private String stripePaymentIntentId;
    @Column(name = "stripe_charge_id", length = 100)
    private String stripeChargeId;
    @Column(name = "stripe_transfer_id", length = 100)
    private String stripeTransferId;
    @Column(name = "dispatch_started_at")
    private Instant dispatchStartedAt;
    /** NULL の旧試行から未送信を推定しない。 */
    @Enumerated(EnumType.STRING)
    @Column(name = "payer_dispatch_stage", length = 24)
    private PayerDispatchStage payerDispatchStage;
    @Column(name = "stripe_transfer_reversal_id", length = 100)
    private String stripeTransferReversalId;
    @Column(name = "stripe_refunded_before")
    private Long stripeRefundedBefore;
    @Column(name = "refund_sequence")
    private Integer refundSequence;
    @Column(name = "settlement_amount")
    private Long settlementAmount;
    @Column(name = "residual_before")
    private Long residualBefore;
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

    @PrePersist
    protected void onCreate() {
        if (status == null) status = Status.RESERVED;
        if (createdAt == null) createdAt = Instant.now();
        if (updatedAt == null) updatedAt = createdAt;
    }

    /** 外部送信の前に独立して commit。結果不明時に同じ返金を新規起票しない。 */
    public void markSending() {
        if (status != Status.RESERVED || dispatchStartedAt != null || !"REFUND".equals(operation)
                || stripePaymentIntentId == null || stripeChargeId == null || stripeTransferId == null
                || refundSequence == null || settlementAmount == null || residualBefore == null || stripeRefundedBefore == null) {
            throw new IllegalStateException("返金試行の送信正本がありません");
        }
        if (feeBearer == FeeBearer.PAYER) {
            if (payerDispatchStage != PayerDispatchStage.READY) {
                throw new IllegalStateException("新方式の支払者負担返金が必要です");
            }
            payerDispatchStage = PayerDispatchStage.REVERSAL_DISPATCHED;
        }
        dispatchStartedAt = Instant.now();
        updatedAt = dispatchStartedAt;
    }

    void recordPayerReversal(String reversalId) {
        if (status != Status.RESERVED || feeBearer != FeeBearer.PAYER || dispatchStartedAt == null
                || payerDispatchStage != PayerDispatchStage.REVERSAL_DISPATCHED
                || stripeTransferReversalId != null || reversalId == null || reversalId.isBlank()) {
            throw new IllegalStateException("送金巻戻しの確定に必要な情報がありません");
        }
        stripeTransferReversalId = reversalId;
        payerDispatchStage = PayerDispatchStage.REVERSAL_VERIFIED;
        updatedAt = Instant.now();
    }

    void claimPayerRefund() {
        if (status != Status.RESERVED || feeBearer != FeeBearer.PAYER || dispatchStartedAt == null
                || payerDispatchStage != PayerDispatchStage.REVERSAL_VERIFIED
                || stripeTransferReversalId == null || stripeTransferReversalId.isBlank()) {
            throw new IllegalStateException("支払者への返金の未送信を確定できません");
        }
        payerDispatchStage = PayerDispatchStage.REFUND_DISPATCHED;
        updatedAt = Instant.now();
    }

    public void complete(ConnectChargeService.RefundResult result) {
        if (status != Status.RESERVED || !escrowId.equals(result.escrowId())) {
            throw new IllegalStateException("エスクロー返金試行の状態が不正です");
        }
        resultStatus = result.status();
        refundedAmount = result.refundedAmount();
        residualAmount = result.residualAmount();
        status = Status.COMPLETED;
        updatedAt = Instant.now();
    }
}
