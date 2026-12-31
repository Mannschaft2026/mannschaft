package com.mannschaft.app.billing.campaign.purchase;

import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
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
    Optional<CampaignPurchaseEntity> findByContractId(UUID contractId);
    boolean existsByContractIdAndCancelConfirmedAtIsNotNull(UUID contractId);

    @Query("""
            SELECT p.contractId FROM CampaignPurchaseEntity p
            WHERE p.contractId IN :contracts AND p.cancelConfirmedAt IS NOT NULL
            """)
    List<UUID> findConfirmedCancellationContractIds(@Param("contracts") Collection<UUID> contracts);

    List<CampaignPurchaseEntity> findByScopeKindAndScopeId(String scopeKind, Long scopeId);
    List<CampaignPurchaseEntity> findByStatusAndScopeKindInAndCancelStartedAtIsNullOrderByIdAsc(
            String status, Collection<String> scopeKinds, Pageable page);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from CampaignPurchaseEntity p where p.contractId = :contractId")
    Optional<CampaignPurchaseEntity> findByContractIdForUpdate(@Param("contractId") UUID contractId);
    List<CampaignPurchaseEntity> findByCancelStartedAtIsNotNullAndCancelConfirmedAtIsNullOrderByCancelStartedAtAscIdAsc(Pageable page);
    List<CampaignPurchaseEntity> findByCampaignIdOrderByIdAsc(UUID campaignId, Pageable page);
    List<CampaignPurchaseEntity> findByCampaignIdAndIdGreaterThanOrderByIdAsc(
            UUID campaignId, UUID id, Pageable page);
    boolean existsByScopeKindAndScopeIdAndStatus(String scopeKind, Long scopeId, String status);
    long countByCampaignIdAndStatusIn(UUID campaignId, Collection<String> statuses);

    List<CampaignPurchaseEntity> findByStatusInAndPayBeforeLessThanEqualOrderByPayBeforeAscIdAsc(
            Collection<String> statuses, Instant deadline, Pageable page);
}
