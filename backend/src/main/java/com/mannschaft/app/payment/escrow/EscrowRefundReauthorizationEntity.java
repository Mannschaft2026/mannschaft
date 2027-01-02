package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.*;
import lombok.*;
import lombok.experimental.SuperBuilder;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "escrow_refund_reauthorizations")
@Getter @NoArgsConstructor(access = AccessLevel.PROTECTED) @SuperBuilder(toBuilder = true)
public class EscrowRefundReauthorizationEntity extends UuidV7Entity {
    @Column(name = "escrow_refund_attempt_id", nullable = false, columnDefinition = "BINARY(16)") private UUID escrowRefundAttemptId;
    @Column(name = "approval_id", nullable = false, unique = true, columnDefinition = "BINARY(16)") private UUID approvalId;
    @Column(name = "actor_user_id", nullable = false) private Long actorUserId;
    /** 旧行を段階移行する間の列。新規の再承認にセッションは保存しない。 */
    @Column(name = "session_hash", length = 64) private String sessionHash;
    @Column(name = "binding_hash", nullable = false, length = 64) private String bindingHash;
    @Column(name = "stripe_refund_id", length = 100) private String stripeRefundId;
    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;
    void recordSentRefund(String refundId) {
        if (stripeRefundId != null || refundId == null || refundId.isBlank()) {
            throw new IllegalStateException("再承認と返金の紐付けが正しくありません");
        }
        stripeRefundId = refundId;
    }

    @PrePersist void created() { if (createdAt == null) createdAt = Instant.now(); }
}
