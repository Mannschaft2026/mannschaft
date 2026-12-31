package com.mannschaft.app.billing.campaign.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import java.util.UUID;
import java.util.List;
import java.util.Collection;

public interface DiscountCampaignScopeRepository extends JpaRepository<DiscountCampaignScopeEntity, UUID> {
    List<DiscountCampaignScopeEntity> findByRevisionId(UUID revisionId);
    List<DiscountCampaignScopeEntity> findByRevisionIdIn(Collection<UUID> revisionIds);
}
