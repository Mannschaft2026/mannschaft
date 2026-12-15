package com.mannschaft.app.notification.credit.repository;

import com.mannschaft.app.notification.credit.entity.SavedCardEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 組織別の保存カードを取得する。 */
public interface SavedCardRepository extends JpaRepository<SavedCardEntity, UUID> {
    Optional<SavedCardEntity> findByIdAndOrganizationId(UUID id, Long organizationId);
    List<SavedCardEntity> findByOrganizationId(Long organizationId);
}
