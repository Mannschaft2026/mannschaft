package com.mannschaft.app.billing.campaign.persistence;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;
import java.time.Instant;
import java.util.UUID;

/** 状態遷移と同じトランザクションで保存する監査原本。 */
@Entity
@Table(name = "discount_campaign_lifecycle_audit")
@SuperBuilder(toBuilder = true)
@NoArgsConstructor
public class DiscountCampaignLifecycleAuditEntity extends UuidV7Entity {
    @Column(nullable = false) private UUID campaignId;
    @Column(nullable = false) private UUID revisionId;
    @Column(nullable = false, length = 16) private String operation;
    @Column(nullable = false) private Long actorId;
    @Column(nullable = false) private UUID requestKey;
    @Column(nullable = false) private Instant occurredAt;
}
