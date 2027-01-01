package com.mannschaft.app.billing.campaign.persistence;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;
import java.util.UUID;

/** 割引施策の永続化情報。 */
@Entity
@Table(name = "discount_campaign_products")
@Getter
@SuperBuilder(toBuilder = true)
@NoArgsConstructor
public class DiscountCampaignProductEntity extends UuidV7Entity {
    @Column(nullable = false) private UUID revisionId;
    @Column(nullable = false, length = 20) private String productKind;
    @Column(nullable = false, length = 100) private String productKey;
}
