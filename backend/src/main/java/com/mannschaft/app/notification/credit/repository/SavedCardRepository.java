package com.mannschaft.app.notification.credit.repository;

import com.mannschaft.app.notification.credit.entity.SavedCardEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import com.mannschaft.app.notification.credit.entity.SavedCardLifecycle;
import org.springframework.data.domain.Pageable;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 組織別の保存カードを取得する。 */
public interface SavedCardRepository extends JpaRepository<SavedCardEntity, UUID> {
    Optional<SavedCardEntity> findByIdAndOrganizationId(UUID id, Long organizationId);
    List<SavedCardEntity> findByOrganizationId(Long organizationId);

    /** 発行元の所属変更と同じトランザクションで、責任者のカードだけ停止する。 */
    default int revokeManagedCards(Long organizationId, Long ownerId, Instant now) {
        var matches = lockManagedCards(organizationId, ownerId, SavedCardLifecycle.Ownership.MANAGER,
                SavedCardLifecycle.State.REVOKED, SavedCardLifecycle.State.REGISTERING);
        var registrations = lockRegisteringCards(organizationId, ownerId, SavedCardLifecycle.State.REGISTERING);
        matches.forEach(card -> card.revoke(now));
        registrations.forEach(card -> card.revoke(now));
        return matches.size() + registrations.size();
    }

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT c FROM SavedCardEntity c WHERE c.organizationId = :organizationId AND c.ownerId = :ownerId "
            + "AND c.ownership = :ownership AND c.state NOT IN (:revoked, :registering) ORDER BY c.id")
    List<SavedCardEntity> lockManagedCards(@Param("organizationId") Long organizationId, @Param("ownerId") Long ownerId,
            @Param("ownership") SavedCardLifecycle.Ownership ownership, @Param("revoked") SavedCardLifecycle.State revoked,
            @Param("registering") SavedCardLifecycle.State registering);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select c from SavedCardEntity c
            where c.organizationId = :organizationId and c.registeredByUserId = :actorId and c.state = :state
            order by c.id
            """)
    List<SavedCardEntity> lockRegisteringCards(@Param("organizationId") Long organizationId, @Param("actorId") Long actorId,
                                              @Param("state") SavedCardLifecycle.State state);

    @Query("SELECT c.id FROM SavedCardEntity c WHERE c.nextDetachAt <= :now ORDER BY c.nextDetachAt, c.id")
    List<UUID> findDueDetachIds(@Param("now") Instant now, Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT c FROM SavedCardEntity c WHERE c.id = :id")
    Optional<SavedCardEntity> lockForDetach(@Param("id") UUID id);
    boolean existsByStripePaymentMethodId(String stripePaymentMethodId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from SavedCardEntity c where c.id = :id and c.organizationId = :organizationId")
    Optional<SavedCardEntity> lockCard(@Param("id") UUID id, @Param("organizationId") Long organizationId);
}
