package com.mannschaft.app.payment.escrow;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface EscrowRefundAttemptRepository extends JpaRepository<EscrowRefundAttempt, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<EscrowRefundAttempt> findByApprovalId(UUID approvalId);
    boolean existsByEscrowIdAndStatus(UUID escrowId, EscrowRefundAttempt.Status status);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM EscrowRefundAttempt a WHERE a.id = :id")
    Optional<EscrowRefundAttempt> findByIdForUpdate(@Param("id") UUID id);

    /** ロック待ち前の一貫読取スナップショットを使わず、現在の予約を確認する。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM EscrowRefundAttempt a WHERE a.escrowId = :escrowId AND a.status = :status")
    List<EscrowRefundAttempt> findCurrentForUpdate(@Param("escrowId") UUID escrowId,
                                                    @Param("status") EscrowRefundAttempt.Status status);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM EscrowRefundAttempt a WHERE a.escrowId = :escrowId AND a.status IN :statuses")
    List<EscrowRefundAttempt> findActiveForUpdate(@Param("escrowId") UUID escrowId,
                                                 @Param("statuses") List<EscrowRefundAttempt.Status> statuses);
}
