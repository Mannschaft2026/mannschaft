package com.mannschaft.app.payment.escrow;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

public interface EscrowRefundAttemptRepository extends JpaRepository<EscrowRefundAttempt, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<EscrowRefundAttempt> findByApprovalId(UUID approvalId);
    boolean existsByEscrowIdAndStatus(UUID escrowId, EscrowRefundAttempt.Status status);
}
