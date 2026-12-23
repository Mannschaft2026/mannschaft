package com.mannschaft.app.billing;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

/** 価格照合待ちの表示・小件数の再照合対象だけを読む。Stripe への通信は行わない。 */
public interface BillingPriceHoldQueryRepository extends Repository<BillingContractEntity, UUID> {
    @Query("SELECT c FROM BillingContractEntity c WHERE c.deletedAt IS NULL "
            + "AND c.priceReconcileReason IS NOT NULL AND (:contractId IS NULL OR c.id = :contractId) "
            + "AND c.status IN (com.mannschaft.app.billing.ContractStatus.ACTIVE, "
            + "com.mannschaft.app.billing.ContractStatus.PAST_DUE) "
            + "ORDER BY c.priceReconcileCheckedAt ASC, c.id ASC")
    Page<BillingContractEntity> findHolds(@Param("contractId") UUID contractId, Pageable pageable);

    /**
     * 初回受付と既存停止を同じ順序で扱う。未照合の受付は受付時刻を使い、NULLの先頭占有を避ける。
     * 照合不能でも checkedAt は進み、依頼markerは残るため、次回の再試行と他契約への順番を両立する。
     */
    @Query("SELECT c.id FROM BillingContractEntity c WHERE c.deletedAt IS NULL "
            + "AND (c.priceReconcileReason IS NOT NULL OR c.priceReconcileRequestedAt IS NOT NULL) "
            + "AND c.pspSubscriptionRef IS NOT NULL "
            + "AND c.status IN (com.mannschaft.app.billing.ContractStatus.ACTIVE, "
            + "com.mannschaft.app.billing.ContractStatus.PAST_DUE) "
            + "ORDER BY COALESCE(c.priceReconcileCheckedAt, c.priceReconcileRequestedAt) ASC, c.id ASC")
    List<UUID> findReconcileTargets(Pageable pageable);
}
