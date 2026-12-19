package com.mannschaft.app.billing.api;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

interface BillingPlanApprovalAttemptRepository extends JpaRepository<BillingPlanApprovalAttemptEntity, UUID> {
    @org.springframework.data.jpa.repository.Modifying
    @org.springframework.data.jpa.repository.Query("update BillingPlanApprovalAttemptEntity a set a.paymentIntentRef = :intent where a.changeId = :changeId and (a.paymentIntentRef is null or a.paymentIntentRef = :intent)")
    int pinPaymentIntent(@org.springframework.data.repository.query.Param("changeId") UUID changeId, @org.springframework.data.repository.query.Param("intent") String intent);

    Optional<BillingPlanApprovalAttemptEntity> findByChangeId(UUID changeId);
    Optional<BillingPlanApprovalAttemptEntity> findByApprovalId(UUID approvalId);
}
