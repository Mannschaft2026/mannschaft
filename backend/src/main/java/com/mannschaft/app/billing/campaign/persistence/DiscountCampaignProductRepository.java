package com.mannschaft.app.billing.campaign.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import java.util.UUID;
import java.util.List;
import java.util.Collection;

public interface DiscountCampaignProductRepository extends JpaRepository<DiscountCampaignProductEntity, UUID> {
    List<DiscountCampaignProductEntity> findByRevisionId(UUID revisionId);
    List<DiscountCampaignProductEntity> findByRevisionIdIn(Collection<UUID> revisionIds);
}
