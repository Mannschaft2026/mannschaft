package com.mannschaft.app.payment.entity;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.AttributeOverride;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/** 認証し直したセッションと、起票済みの同じ請求試行の紐付け。 */
@Entity
@Table(name = "payment_request_resume_grants", uniqueConstraints =
        @UniqueConstraint(name = "uk_pr_resume_attempt_key", columnNames = {"attempt_id", "client_key_hash"}))
@AttributeOverride(name = "id", column = @Column(name = "approval_id", columnDefinition = "BINARY(16)"))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PaymentRequestResumeGrantEntity extends UuidV7Entity {
    @Column(name = "attempt_id", nullable = false)
    private UUID attemptId;
    @Column(nullable = false, length = 128)
    private String sessionHash;
    @Column(name = "client_key_hash", nullable = false, columnDefinition = "CHAR(64)")
    private String clientKeyHash;

    public PaymentRequestResumeGrantEntity(UUID approvalId, UUID attemptId, String sessionHash, String clientKeyHash) {
        setId(approvalId);
        this.attemptId = attemptId;
        this.sessionHash = sessionHash;
        this.clientKeyHash = clientKeyHash;
    }

    public UUID getApprovalId() {
        return getId();
    }
}
