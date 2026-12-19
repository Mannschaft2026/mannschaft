package com.mannschaft.app.payment.repository;

import com.mannschaft.app.payment.entity.MemberRefundAttemptEntity;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** 会費返金試行の再送・監査に用いる。 */
public interface MemberRefundAttemptRepository extends JpaRepository<MemberRefundAttemptEntity, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<MemberRefundAttemptEntity> findByApprovalId(UUID approvalId);

    boolean existsByMemberPaymentIdAndStatusNot(Long memberPaymentId, MemberRefundAttemptEntity.Status status);

    @Query("SELECT CASE WHEN COUNT(a) > 0 THEN true ELSE false END FROM MemberRefundAttemptEntity a, MemberPaymentEntity p "
            + "WHERE p.id = a.memberPaymentId AND p.escrowTransactionId = :escrowId AND a.status <> :failed")
    boolean existsActiveForEscrow(@Param("escrowId") UUID escrowId,
                                  @Param("failed") MemberRefundAttemptEntity.Status failed);
}
