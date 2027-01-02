package com.mannschaft.app.billing.api;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

interface BillingCheckoutAttemptRepository extends JpaRepository<BillingCheckoutAttemptEntity, UUID> {
    Optional<BillingCheckoutAttemptEntity> findByQuoteId(UUID quoteId);

    Optional<BillingCheckoutAttemptEntity> findByStripeSubscriptionRef(String stripeSubscriptionRef);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from BillingCheckoutAttemptEntity a where a.id = :id")
    Optional<BillingCheckoutAttemptEntity> findByIdForUpdate(@Param("id") UUID id);
}
