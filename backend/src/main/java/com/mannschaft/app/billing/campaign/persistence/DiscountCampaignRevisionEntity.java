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
@Table(name = "discount_campaign_revisions")
@Getter
@Setter
@SuperBuilder(toBuilder = true)
@NoArgsConstructor
public class DiscountCampaignRevisionEntity extends UuidV7Entity {
    @Column(nullable = false) private UUID campaignId;
    @Column(nullable = false) private int revisionNumber;
    @Column(nullable = false) private Instant startsAt;
    @Column(nullable = false) private Instant endsAt;
    @Column(nullable = false) private int discountBps;
    @Column(nullable = false, length = 20) private String duration;
    private Integer months;
    private Integer usageLimit;
    @Column(nullable = false) private Long createdBy;
    @Column(nullable = false) private Instant createdAt;
}
