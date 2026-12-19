package com.mannschaft.app.payment.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.time.LocalDateTime;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/** 消費されたまとめ承認と、同じ利用者・トークンとの永続的な対応。 */
@Entity
@Table(name = "member_payment_batch_approval_attempts")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class MemberPaymentBatchApprovalEntity extends com.mannschaft.app.common.entity.UuidV7Entity {
    @Column(name = "approval_id", nullable = false, unique = true, length = 36, columnDefinition = "CHAR(36)") private String approvalId;
    @Column(name = "payer_user_id", nullable = false) private Long payerUserId;
    @Column(name = "session_hash", nullable = false, length = 128) private String sessionHash;
    @Column(name = "binding_json", nullable = false, columnDefinition = "TEXT") private String bindingJson;
    @Column(name = "created_at", nullable = false, columnDefinition = "DATETIME(6) DEFAULT CURRENT_TIMESTAMP(6)")
    private LocalDateTime createdAt;
}
