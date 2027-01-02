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
    private Instant cancelStartedAt;
    private Instant cancelConfirmedAt;
    private UUID cancelOperationId;
    @Column(nullable = false) private Instant createdAt;
    @Column(nullable = false) private Instant updatedAt;
    @Version private long version;

    public void reserve(UUID contract, Instant now) {
        if (!"QUOTED".equals(status)) throw new IllegalStateException("見積状態が不正です");
        contractId = contract;
        transition("RESERVED", now);
    }

    public void attachSetup(String session, Instant now) {
        if (!"RESERVED".equals(status) || (stripeSessionId != null && !stripeSessionId.equals(session))) {
            throw new IllegalStateException("決済手段の登録状態が不正です");
        }
        stripeSessionId = session;
        updatedAt = now;
    }

    public void confirm(String snapshotWithConfirmation, Instant now) {
        if (!"RESERVED".equals(status)) throw new IllegalStateException("購入予約の状態が不正です");
        quoteSnapshot = snapshotWithConfirmation;
        transition("CONFIRMED", now);
    }

    public void transition(String next, Instant now) {
        status = next;
        updatedAt = now;
    }

    public void apply(String schedule, Instant now) {
        if (!"CONFIRMED".equals(status) || (stripeScheduleId != null && !stripeScheduleId.equals(schedule))) {
            throw new IllegalStateException("権利確定の状態が不正です");
        }
        stripeScheduleId = schedule;
        transition("APPLIED", now);
    }

    public void startCancel(Instant now, UUID operationId) {
        if (cancelStartedAt != null && !operationId.equals(cancelOperationId)) throw new IllegalStateException("解約処理が進行中です");
        cancelStartedAt = now;
        cancelOperationId = operationId;
    }

    public void confirmCancel(Instant now) {
        if (cancelStartedAt == null) throw new IllegalStateException("解約予約がありません");
        cancelConfirmedAt = now;
    }
}
