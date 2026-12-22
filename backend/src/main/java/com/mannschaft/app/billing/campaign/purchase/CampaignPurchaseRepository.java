package com.mannschaft.app.billing.campaign.purchase;

import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** 予約件数は親キャンペーン行をロックしたトランザクション内で取得する。 */
public interface CampaignPurchaseRepository extends JpaRepository<CampaignPurchaseEntity, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from CampaignPurchaseEntity p where p.id = :id")
    Optional<CampaignPurchaseEntity> findByIdForUpdate(@Param("id") UUID id);

    Optional<CampaignPurchaseEntity> findByQuoteId(UUID quoteId);
    Optional<CampaignPurchaseEntity> findByStripeInvoiceId(String invoiceId);
    Optional<CampaignPurchaseEntity> findByStripeScheduleId(String scheduleId);
    long countByCampaignIdAndStatusIn(UUID campaignId, Collection<String> statuses);
}
