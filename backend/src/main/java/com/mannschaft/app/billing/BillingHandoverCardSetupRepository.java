package com.mannschaft.app.billing;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

interface BillingHandoverCardSetupRepository extends JpaRepository<BillingHandoverCardSetupEntity, UUID> {
    Optional<BillingHandoverCardSetupEntity> findByApprovalId(UUID approvalId);

    @Modifying
    @Query("DELETE FROM BillingHandoverCardSetupEntity setup WHERE setup.userId = :userId")
    int deleteAllForPurge(Long userId);

    @Query("""
            SELECT setup FROM BillingHandoverCardSetupEntity setup
             WHERE setup.handoverId = :handoverId AND setup.userId = :userId AND setup.sessionHash = :sessionHash
               AND setup.expiresAt > :now AND setup.confirmedAt IS NOT NULL
             ORDER BY setup.confirmedAt DESC, setup.approvalId DESC
            """)
    List<BillingHandoverCardSetupEntity> findConfirmed(
            UUID handoverId, Long userId, String sessionHash, Instant now, Pageable page);
}
