package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

/** 承認済みのエスクロー決済情報を同一取引に結び付ける永続記録。 */
@Entity
@Table(name = "escrow_approval_attempts", uniqueConstraints = @UniqueConstraint(columnNames = "approval_id"))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder
public class EscrowApprovalAttempt extends UuidV7Entity {
    @Column(name = "approval_id", nullable = false, columnDefinition = "BINARY(16)")
    private UUID approvalId;
    @Column(name = "escrow_id", nullable = false, columnDefinition = "BINARY(16)")
    private UUID escrowId;
    @Column(name = "binding_hash", nullable = false, length = 64)
    private String bindingHash;
}
