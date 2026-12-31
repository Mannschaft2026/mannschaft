package com.mannschaft.app.billing.campaign.persistence;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface DiscountCampaignRepository extends JpaRepository<DiscountCampaignEntity, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from DiscountCampaignEntity c where c.id = :id")
    Optional<DiscountCampaignEntity> findByIdForUpdate(@Param("id") UUID id);

    Optional<DiscountCampaignEntity> findByCreatedByAndCreationRequestId(Long createdBy, UUID creationRequestId);

    List<DiscountCampaignEntity> findAllByOrderByIdAsc(Pageable pageable);
    List<DiscountCampaignEntity> findAllByIdGreaterThanOrderByIdAsc(UUID id, Pageable pageable);
}
