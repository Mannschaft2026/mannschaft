package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.BillingContractEntity;
import com.mannschaft.app.billing.EntitlementScopeKind;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;
import java.util.UUID;

/** 認可済みscopeの停止だけをDBで絞る。 */
public interface BillingScopedPriceHoldQueryRepository extends Repository<BillingContractEntity, UUID> {
    @Query("SELECT c FROM BillingContractEntity c WHERE c.deletedAt IS NULL "
            + "AND c.scopeKind = :scopeKind AND c.scopeId = :scopeId AND c.priceReconcileReason IS NOT NULL "
            + "AND c.status IN (com.mannschaft.app.billing.ContractStatus.ACTIVE, "
            + "com.mannschaft.app.billing.ContractStatus.PAST_DUE) "
            + "ORDER BY c.priceReconcileCheckedAt ASC, c.id ASC")
    Page<BillingContractEntity> findForScope(@Param("scopeKind") EntitlementScopeKind scopeKind,
                                             @Param("scopeId") Long scopeId, Pageable pageable);
}
