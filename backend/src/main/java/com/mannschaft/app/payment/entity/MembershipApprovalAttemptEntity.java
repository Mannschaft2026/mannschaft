package com.mannschaft.app.payment.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.sql.Timestamp;

/** 課金操作の永続意図。更新は MembershipApprovalAttemptStore の条件付き更新に集約する。 */
@Entity
@Table(name = "membership_approval_attempts", uniqueConstraints = {
        @UniqueConstraint(name = "uk_membership_attempt_approval", columnNames = "approval_id"),
        @UniqueConstraint(name = "uk_membership_attempt_active", columnNames = {"operation", "item_id", "beneficiary_id", "active_slot"})
})
public class MembershipApprovalAttemptEntity {
    @Id @Column(columnDefinition = "CHAR(36)") private String id;
    @Column(name = "approval_id", nullable = false, columnDefinition = "CHAR(36)") private String approvalId;
    @Column(nullable = false, length = 16) private String operation;
    @Column(name = "item_id", nullable = false) private Long itemId;
    @Column(name = "beneficiary_id", nullable = false) private Long beneficiaryId;
    @Column(name = "actor_id", nullable = false) private Long actorId;
    @Column(name = "token_hash", nullable = false, columnDefinition = "CHAR(64)") private String tokenHash;
    @Column(nullable = false, columnDefinition = "TEXT") private String snapshot;
    @Column(nullable = false, length = 24) private String stage;
    @Column(name = "active_slot", insertable = false, updatable = false,
            columnDefinition = "TINYINT GENERATED ALWAYS AS (CASE WHEN stage IN ('RESERVED', 'CONSUMING', 'AUTHORIZED', 'STARTED', 'CHARGED', 'SUBSCRIBED', 'UNCERTAIN') THEN 1 ELSE NULL END) STORED")
    private Byte activeSlot;
    @Column(name = "initial_charge_id", length = 255) private String initialChargeId;
    @Column(name = "subscription_id", length = 255) private String subscriptionId;
    @Column(name = "created_at", nullable = false, columnDefinition = "TIMESTAMP(6) DEFAULT CURRENT_TIMESTAMP(6)") private Timestamp createdAt;
    @Column(name = "updated_at", nullable = false, columnDefinition = "TIMESTAMP(6) DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6)") private Timestamp updatedAt;
    protected MembershipApprovalAttemptEntity() { }
}
