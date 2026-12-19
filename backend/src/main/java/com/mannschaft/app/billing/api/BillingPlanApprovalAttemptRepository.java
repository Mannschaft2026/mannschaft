package com.mannschaft.app.billing.api;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface BillingPlanApprovalAttemptRepository extends JpaRepository<BillingPlanApprovalAttemptEntity, UUID> {
    Optional<BillingPlanApprovalAttemptEntity> findByChangeId(UUID changeId);
    Optional<BillingPlanApprovalAttemptEntity> findByApprovalId(UUID approvalId);
}
