package com.mannschaft.app.payment.escrow;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface EscrowRefundAttemptRepository extends JpaRepository<EscrowRefundAttempt, UUID> {
    @Query("""
            SELECT a FROM EscrowRefundAttempt a
            WHERE a.actorUserId = :userId AND a.operation = 'REFUND' AND a.status = :attemptStatus
                AND a.dispatchStartedAt IS NOT NULL AND a.feeBearer = :feeBearer
                AND EXISTS (
                    SELECT 1 FROM RefundEntity r
                    WHERE r.escrowRefundAttemptId = a.id AND r.escrowTransactionId = a.escrowId
                      AND r.refundedByUserId = :userId AND r.status = :refundStatus
                      AND r.amount = a.settlementAmount AND UPPER(r.currency) = UPPER(a.currency)
                      AND r.stripeRefundId <> '')
            ORDER BY a.id
            """)
    List<EscrowRefundAttempt> findPendingWithdrawalRefunds(@Param("userId") long userId,
            @Param("attemptStatus") EscrowRefundAttempt.Status attemptStatus, @Param("feeBearer") FeeBearer feeBearer,
            @Param("refundStatus") RefundStatus refundStatus, Pageable pageable);

    @Query("""
            SELECT a FROM EscrowRefundAttempt a
            WHERE a.actorUserId = :userId AND a.operation = 'REFUND' AND a.status = :attemptStatus
                AND a.dispatchStartedAt IS NOT NULL AND a.feeBearer = :feeBearer
                AND a.payerDispatchStage = :stage AND a.stripeTransferReversalId IS NOT NULL
                AND NOT EXISTS (SELECT 1 FROM RefundEntity r WHERE r.escrowRefundAttemptId = a.id)
            ORDER BY a.id
            """)
    List<EscrowRefundAttempt> findUnrecordedWithdrawalRefunds(@Param("userId") long userId,
            @Param("attemptStatus") EscrowRefundAttempt.Status attemptStatus, @Param("feeBearer") FeeBearer feeBearer,
            @Param("stage") EscrowRefundAttempt.PayerDispatchStage stage, Pageable pageable);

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
