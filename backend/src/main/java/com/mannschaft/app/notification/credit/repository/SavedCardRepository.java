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
                SavedCardLifecycle.State.REVOKED);
        matches.forEach(card -> card.revoke(now));
        return matches.size();
    }

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT c FROM SavedCardEntity c WHERE c.organizationId = :organizationId AND c.ownerId = :ownerId "
            + "AND c.ownership = :ownership AND c.state <> :revoked ORDER BY c.id")
    List<SavedCardEntity> lockManagedCards(@Param("organizationId") Long organizationId, @Param("ownerId") Long ownerId,
            @Param("ownership") SavedCardLifecycle.Ownership ownership, @Param("revoked") SavedCardLifecycle.State revoked);

    /** 退会受付時にも所在組織に関係なく名義人のカードを停止する。 */
    default void revokeAllManagedCards(Long ownerId, Instant now) {
        lockAllManagedCards(ownerId, SavedCardLifecycle.Ownership.MANAGER, SavedCardLifecycle.State.REVOKED)
                .forEach(card -> card.revoke(now));
    }

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT c FROM SavedCardEntity c WHERE c.ownerId = :ownerId AND c.ownership = :ownership "
            + "AND c.state <> :revoked ORDER BY c.id")
    List<SavedCardEntity> lockAllManagedCards(@Param("ownerId") Long ownerId,
            @Param("ownership") SavedCardLifecycle.Ownership ownership, @Param("revoked") SavedCardLifecycle.State revoked);

    @Query("SELECT c.id FROM SavedCardEntity c WHERE c.nextDetachAt <= :now ORDER BY c.nextDetachAt, c.id")
    List<UUID> findDueDetachIds(@Param("now") Instant now, Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT c FROM SavedCardEntity c WHERE c.id = :id")
    Optional<SavedCardEntity> lockForDetach(@Param("id") UUID id);
}
