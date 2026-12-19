package com.mannschaft.app.payment.repository;

import com.mannschaft.app.payment.entity.MembershipCardSetupEntity;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface MembershipCardSetupRepository extends JpaRepository<MembershipCardSetupEntity, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM MembershipCardSetupEntity s WHERE s.approvalId = :approvalId AND s.userId = :userId")
    Optional<MembershipCardSetupEntity> lockByApprovalId(UUID approvalId, Long userId);

    @Modifying
    @Query("DELETE FROM MembershipCardSetupEntity s WHERE s.userId = :userId AND s.expiresAt <= :cutoff")
    void deleteExpiredForUser(Long userId, Instant cutoff);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM MembershipCardSetupEntity s WHERE s.setupIntentId = :setupIntentId AND s.userId = :userId")
    Optional<MembershipCardSetupEntity> lockForConfirmation(String setupIntentId, Long userId);
}
