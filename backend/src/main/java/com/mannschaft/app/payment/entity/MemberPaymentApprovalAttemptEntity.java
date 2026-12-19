package com.mannschaft.app.payment.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.LocalDateTime;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/** 承認消費後に確保した、会費の決済試行。更新は専用サービスが行う。 */
@Entity
@Table(name = "member_payment_approval_attempts", uniqueConstraints = {
        @UniqueConstraint(name = "uk_member_payment_active_obligation", columnNames = "active_obligation"),
        @UniqueConstraint(name = "uk_member_payment_approval_payment", columnNames = "member_payment_id")
})
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class MemberPaymentApprovalAttemptEntity extends com.mannschaft.app.common.entity.UuidV7Entity {
    @Column(name = "approval_id", nullable = false, unique = true, length = 36, columnDefinition = "CHAR(36)") private String approvalId;
    @Column(name = "active_obligation", length = 64) private String activeObligation;
    @Column(name = "payer_user_id", nullable = false) private Long payerUserId;
    @Column(name = "beneficiary_user_id", nullable = false) private Long beneficiaryUserId;
    @Column(name = "payment_item_id", nullable = false) private Long paymentItemId;
    @Column(name = "session_hash", nullable = false, length = 128) private String sessionHash;
    @Column(name = "client_key_hash", nullable = false, length = 128) private String clientKeyHash;
    @Column(name = "binding_json", nullable = false, columnDefinition = "TEXT") private String bindingJson;
    @Column(name = "snapshot_json", nullable = false, columnDefinition = "TEXT") private String snapshotJson;
    @Column(name = "member_payment_id") private Long memberPaymentId;
    @Column(name = "attempt_state", nullable = false, length = 16, columnDefinition = "VARCHAR(16) DEFAULT 'RESERVED'")
    private String attemptState;
    @Column(name = "sending_started_at") private LocalDateTime sendingStartedAt;
    @Column(name = "created_at", nullable = false, columnDefinition = "DATETIME(6) DEFAULT CURRENT_TIMESTAMP(6)")
    private LocalDateTime createdAt;
    @Column(name = "updated_at", nullable = false, columnDefinition = "DATETIME(6) DEFAULT CURRENT_TIMESTAMP(6)")
    private LocalDateTime updatedAt;
}
