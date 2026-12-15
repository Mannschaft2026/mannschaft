package com.mannschaft.app.notification.credit.repository;

import com.mannschaft.app.notification.credit.entity.SavedCardEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import com.mannschaft.app.notification.credit.entity.SavedCardLifecycle;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 組織別の保存カードを取得する。 */
public interface SavedCardRepository extends JpaRepository<SavedCardEntity, UUID> {
    Optional<SavedCardEntity> findByIdAndOrganizationId(UUID id, Long organizationId);
    List<SavedCardEntity> findByOrganizationId(Long organizationId);

    /** 発行元の所属変更と同じトランザクションで、責任者のカードだけ停止する。 */
    default int revokeManagedCards(Long organizationId, Long ownerId) {
        var matches = lockManagedCards(organizationId, ownerId, SavedCardLifecycle.Ownership.MANAGER,
                SavedCardLifecycle.State.REVOKED);
        matches.forEach(SavedCardEntity::revoke);
        return matches.size();
    }

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT c FROM SavedCardEntity c WHERE c.organizationId = :organizationId AND c.ownerId = :ownerId "
            + "AND c.ownership = :ownership AND c.state <> :revoked ORDER BY c.id")
    List<SavedCardEntity> lockManagedCards(@Param("organizationId") Long organizationId, @Param("ownerId") Long ownerId,
            @Param("ownership") SavedCardLifecycle.Ownership ownership, @Param("revoked") SavedCardLifecycle.State revoked);
}
