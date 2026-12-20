package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.*;
import lombok.*;
import lombok.experimental.SuperBuilder;
import java.time.LocalDateTime;
import java.util.UUID;

@Entity
@Table(name = "escrow_refund_reauthorizations")
@Getter @NoArgsConstructor(access = AccessLevel.PROTECTED) @SuperBuilder(toBuilder = true)
public class EscrowRefundReauthorizationEntity extends UuidV7Entity {
    @Column(name = "escrow_refund_attempt_id", nullable = false, columnDefinition = "BINARY(16)") private UUID escrowRefundAttemptId;
    @Column(name = "approval_id", nullable = false, unique = true, columnDefinition = "BINARY(16)") private UUID approvalId;
    @Column(name = "actor_user_id", nullable = false) private Long actorUserId;
    @Column(name = "session_hash", nullable = false, length = 64) private String sessionHash;
    @Column(name = "binding_hash", nullable = false, length = 64) private String bindingHash;
    @Column(name = "stripe_refund_id", length = 100) private String stripeRefundId;
    @Column(name = "created_at", nullable = false, updatable = false) private LocalDateTime createdAt;
    @PrePersist void created() { if (createdAt == null) createdAt = LocalDateTime.now(); }
}
