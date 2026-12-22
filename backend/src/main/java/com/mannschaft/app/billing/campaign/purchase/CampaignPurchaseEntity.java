package com.mannschaft.app.billing.campaign.purchase;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.UUID;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

/** 施策の購入予約と外部決済の照合情報。 */
@Entity
@Table(name = "campaign_purchases")
@Getter
@SuperBuilder(toBuilder = true)
@NoArgsConstructor
public class CampaignPurchaseEntity extends UuidV7Entity {
    @Column(nullable = false) private UUID campaignId;
    @Column(nullable = false) private UUID revisionId;
    @Column(nullable = false) private UUID quoteId;
    @Column(nullable = false) private Long actorId;
    @Column(nullable = false, length = 20) private String scopeKind;
    @Column(nullable = false) private Long scopeId;
    private Long organizationId;
    @Column(nullable = false, length = 20) private String productKind;
    @Column(nullable = false, length = 100) private String productKey;
    @Column(nullable = false, length = 20) private String status;
    @Column(nullable = false, columnDefinition = "LONGTEXT") private String quoteSnapshot;
    @Column(nullable = false, length = 3) private String currency;
    @Column(nullable = false) private long expectedAmount;
    @Column(nullable = false) private Instant payBefore;
    @Column(nullable = false, length = 128) private String operationKey;
    private UUID contractId;
    private String stripeSessionId;
    private String stripeInvoiceId;
    private String stripeScheduleId;
    @Column(nullable = false) private Instant createdAt;
    @Column(nullable = false) private Instant updatedAt;
    @Version private long version;
}
