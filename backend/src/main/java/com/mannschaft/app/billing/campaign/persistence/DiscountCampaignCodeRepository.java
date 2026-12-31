package com.mannschaft.app.billing.campaign.persistence;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface DiscountCampaignCodeRepository extends JpaRepository<DiscountCampaignCodeEntity, UUID> {
    Optional<DiscountCampaignCodeEntity> findByRevisionId(UUID revisionId);

    Optional<DiscountCampaignCodeEntity> findByCodeHash(String codeHash);
}
