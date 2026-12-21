package com.mannschaft.app.payment.escrow;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface EscrowRefundReauthorizationRepository extends JpaRepository<EscrowRefundReauthorizationEntity, UUID> {
    Optional<EscrowRefundReauthorizationEntity> findByApprovalId(UUID approvalId);
    Optional<EscrowRefundReauthorizationEntity> findByEscrowRefundAttemptIdAndActorUserIdAndStripeRefundIdIsNull(
            UUID escrowRefundAttemptId, Long actorUserId);
}
