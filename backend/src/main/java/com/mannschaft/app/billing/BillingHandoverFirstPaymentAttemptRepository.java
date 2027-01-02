package com.mannschaft.app.billing;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

/** 書き込みは所有する引継ぎ行をロックしたトランザクションで行う。 */
interface BillingHandoverFirstPaymentAttemptRepository extends JpaRepository<BillingHandoverFirstPaymentAttempt, UUID> {
    Optional<BillingHandoverFirstPaymentAttempt> findByApprovalId(UUID approvalId);
}
