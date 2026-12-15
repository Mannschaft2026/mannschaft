package com.mannschaft.app.notification.credit.repository;

import com.mannschaft.app.notification.credit.entity.SavedCardEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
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
        return revokeManagedCardsMatching(organizationId, ownerId, SavedCardLifecycle.Ownership.MANAGER,
                SavedCardLifecycle.State.REVOKED);
    }

    @Modifying(flushAutomatically = true)
    @Query("UPDATE SavedCardEntity c SET c.state = :revoked, c.version = c.version + 1, c.updatedAt = CURRENT_TIMESTAMP "
            + "WHERE c.organizationId = :organizationId AND c.ownerId = :ownerId "
            + "AND c.ownership = :ownership AND c.state <> :revoked")
    int revokeManagedCardsMatching(@Param("organizationId") Long organizationId, @Param("ownerId") Long ownerId,
            @Param("ownership") SavedCardLifecycle.Ownership ownership, @Param("revoked") SavedCardLifecycle.State revoked);
}
