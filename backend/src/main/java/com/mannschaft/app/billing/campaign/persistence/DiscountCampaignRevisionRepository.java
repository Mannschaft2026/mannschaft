package com.mannschaft.app.billing.campaign.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import java.util.UUID;

public interface DiscountCampaignRevisionRepository extends JpaRepository<DiscountCampaignRevisionEntity, UUID> {
}
