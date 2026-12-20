package com.mannschaft.app.payment.entity;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.*;
import lombok.*;
import lombok.experimental.SuperBuilder;
import java.time.Instant;
import java.util.UUID;

/** 元の承認を変更せず、同じ返金試行に再認証を追記する。 */
@Entity
@Table(name = "member_refund_reauthorizations")
@Getter @NoArgsConstructor(access = AccessLevel.PROTECTED) @SuperBuilder(toBuilder = true)
public class MemberRefundReauthorizationEntity extends UuidV7Entity {
    @Column(name = "member_refund_attempt_id", nullable = false, columnDefinition = "BINARY(16)") private UUID memberRefundAttemptId;
    @Column(name = "approval_id", nullable = false, unique = true, columnDefinition = "BINARY(16)") private UUID approvalId;
    @Column(name = "actor_user_id") private Long actorUserId;
    @Column(name = "session_hash", length = 64) private String sessionHash;
    @Column(name = "binding_hash", length = 64) private String bindingHash;
    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;
    public void clearTerminalIdentity() {
        actorUserId = null;
        sessionHash = null;
        bindingHash = null;
    }
    @PrePersist void created() { if (createdAt == null) createdAt = Instant.now(); }
}
