package com.mannschaft.app.payment.escrow;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface EscrowApprovalAttemptRepository extends JpaRepository<EscrowApprovalAttempt, UUID> {
    Optional<EscrowApprovalAttempt> findByApprovalId(UUID approvalId);
}
