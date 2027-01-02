package com.mannschaft.app.billing.api;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** V196 idempotency lease の所有者付き CAS query。 */
public interface BillingApiIdempotencyJpaRepository
        extends JpaRepository<BillingApiIdempotencyEntity, UUID> {

    /** {@code uk_bai_actor_request} と同じ 4 点で既存の冪等レコードを逆引きする。 */
    Optional<BillingApiIdempotencyEntity> findByActorIdAndHttpMethodAndRequestPathAndIdempotencyKey(
            Long actorId, String httpMethod, String requestPath, String idempotencyKey);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update BillingApiIdempotencyEntity entity
               set entity.status = com.mannschaft.app.billing.api.BillingIdempotencyStatus.FAILED,
                   entity.responseStatus = :responseStatus,
                   entity.responseJson = :responseJson,
                   entity.completedAt = :completedAt
             where entity.id = :id
               and entity.status = com.mannschaft.app.billing.api.BillingIdempotencyStatus.PROCESSING
               and entity.leaseOwner = :leaseOwner
            """)
    int failIfLeaseOwner(@Param("id") UUID id,
                         @Param("leaseOwner") String leaseOwner,
                         @Param("responseStatus") Integer responseStatus,
                         @Param("responseJson") String responseJson,
                         @Param("completedAt") Instant completedAt);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update BillingApiIdempotencyEntity entity
               set entity.status = com.mannschaft.app.billing.api.BillingIdempotencyStatus.SUCCEEDED,
                   entity.responseStatus = :responseStatus,
                   entity.responseJson = :responseJson,
                   entity.completedAt = :completedAt
             where entity.id = :id
               and entity.status = com.mannschaft.app.billing.api.BillingIdempotencyStatus.PROCESSING
               and entity.leaseOwner = :leaseOwner
            """)
    int completeIfLeaseOwner(@Param("id") UUID id,
                             @Param("leaseOwner") String leaseOwner,
                             @Param("responseStatus") int responseStatus,
                             @Param("responseJson") String responseJson,
                             @Param("completedAt") Instant completedAt);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update BillingApiIdempotencyEntity entity
               set entity.status = com.mannschaft.app.billing.api.BillingIdempotencyStatus.SUCCEEDED,
                   entity.responseStatus = :responseStatus,
                   entity.responseJson = :responseJson,
                   entity.completedAt = :completedAt
             where entity.id = :id
               and entity.httpMethod = 'DELETE'
               and entity.requestHash = :requestHash
               and entity.status = com.mannschaft.app.billing.api.BillingIdempotencyStatus.FAILED
               and entity.responseStatus is null and entity.responseJson is null
            """)
    int completeRecoveredResume(@Param("id") UUID id, @Param("requestHash") String requestHash,
                                @Param("responseStatus") int responseStatus, @Param("responseJson") String responseJson,
                                @Param("completedAt") Instant completedAt);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update BillingApiIdempotencyEntity entity
               set entity.leaseOwner = :newLeaseOwner,
                   entity.leaseExpiresAt = :newLeaseExpiry
             where entity.id = :id
               and entity.status = com.mannschaft.app.billing.api.BillingIdempotencyStatus.PROCESSING
               and entity.leaseOwner = :previousLeaseOwner
               and entity.leaseExpiresAt = :observedExpiry
               and entity.leaseExpiresAt <= :now
            """)
    int recoverStaleLease(@Param("id") UUID id,
                          @Param("previousLeaseOwner") String previousLeaseOwner,
                          @Param("observedExpiry") Instant observedExpiry,
                          @Param("newLeaseOwner") String newLeaseOwner,
                          @Param("newLeaseExpiry") Instant newLeaseExpiry,
                          @Param("now") Instant now);

    /** 有効なownerだけを延長し、期限切れ後の旧workerによる復活を許さない。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update BillingApiIdempotencyEntity entity
               set entity.leaseExpiresAt = :newLeaseExpiry
             where entity.id = :id
               and entity.status = com.mannschaft.app.billing.api.BillingIdempotencyStatus.PROCESSING
               and entity.leaseOwner = :leaseOwner
               and entity.leaseExpiresAt > :now
            """)
    int renewLease(@Param("id") UUID id, @Param("leaseOwner") String leaseOwner,
                   @Param("now") Instant now, @Param("newLeaseExpiry") Instant newLeaseExpiry);
}
