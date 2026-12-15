package com.mannschaft.app.notification.credit.repository;

import com.mannschaft.app.notification.credit.entity.SavedCardEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 組織別の保存カードを取得する。 */
public interface SavedCardRepository extends JpaRepository<SavedCardEntity, UUID> {
    Optional<SavedCardEntity> findByIdAndOrganizationId(UUID id, Long organizationId);
    List<SavedCardEntity> findByOrganizationId(Long organizationId);

    boolean existsByStripePaymentMethodId(String stripePaymentMethodId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from SavedCardEntity c where c.id = :id and c.organizationId = :organizationId")
    Optional<SavedCardEntity> lockCard(@Param("id") UUID id, @Param("organizationId") Long organizationId);
}
