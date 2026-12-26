package com.mannschaft.app.billing.campaign.persistence;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;
import java.time.Instant;
import java.util.UUID;

/** 割引施策の永続化情報。 */
@Entity
@Table(name = "discount_campaign_revisions")
@Getter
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
