package com.mannschaft.app.billing.campaign.persistence;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.UUID;

public interface DiscountCampaignRepository extends JpaRepository<DiscountCampaignEntity, UUID> {
    List<DiscountCampaignEntity> findAllByOrderByIdAsc(Pageable pageable);
    List<DiscountCampaignEntity> findAllByIdGreaterThanOrderByIdAsc(UUID id, Pageable pageable);
}
