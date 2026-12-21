package com.mannschaft.app.billing.campaign.persistence;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.experimental.SuperBuilder;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "discount_campaign_scopes")
@Getter
@Setter
@SuperBuilder(toBuilder = true)
@NoArgsConstructor
public class DiscountCampaignScopeEntity extends UuidV7Entity {
    @Column(nullable = false) private UUID revisionId;
    @Column(nullable = false, length = 20) private String scopeKind;
}
