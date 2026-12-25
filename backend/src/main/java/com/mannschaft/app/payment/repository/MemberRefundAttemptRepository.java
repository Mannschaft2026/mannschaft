package com.mannschaft.app.payment.repository;

import com.mannschaft.app.payment.entity.MemberRefundAttemptEntity;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** 会費返金試行の再送・監査に用いる。 */
public interface MemberRefundAttemptRepository extends JpaRepository<MemberRefundAttemptEntity, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<MemberRefundAttemptEntity> findByApprovalId(UUID approvalId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM MemberRefundAttemptEntity a WHERE a.id = :id")
    Optional<MemberRefundAttemptEntity> findForUpdate(@Param("id") UUID id);

    List<MemberRefundAttemptEntity> findByMemberPaymentIdAndStatusNot(Long paymentId,
                                                                     MemberRefundAttemptEntity.Status failed);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM MemberRefundAttemptEntity a WHERE a.memberPaymentId = :paymentId AND a.status <> :failed")
    List<MemberRefundAttemptEntity> findCurrentForUpdate(@Param("paymentId") Long paymentId,
                                                        @Param("failed") MemberRefundAttemptEntity.Status failed);

    List<MemberRefundAttemptEntity> findByActorUserIdAndStatusInOrderByUpdatedAtAscIdAsc(
            Long actorUserId, List<MemberRefundAttemptEntity.Status> statuses, Pageable page);

    @Query("SELECT CASE WHEN COUNT(a) > 0 THEN true ELSE false END FROM MemberRefundAttemptEntity a, MemberPaymentEntity p "
            + "WHERE p.id = a.memberPaymentId AND p.escrowTransactionId = :escrowId AND a.status <> :failed")
    boolean existsActiveForEscrow(@Param("escrowId") UUID escrowId,
                                  @Param("failed") MemberRefundAttemptEntity.Status failed);
}
