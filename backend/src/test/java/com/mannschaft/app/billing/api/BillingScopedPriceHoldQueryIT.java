package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.*;
import com.mannschaft.app.common.paging.PageRequests;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDateTime;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import static org.assertj.core.api.Assertions.assertThat;

/** 実DBでscope種別・IDの両方、削除/状態、ページ境界を確認する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class BillingScopedPriceHoldQueryIT extends AbstractMySqlIntegrationTest {
    @Autowired BillingScopedPriceHoldQueryRepository holds;
    @Autowired BillingContractRepository contracts;

    @Test @Transactional
    void onlyTargetScopeHoldsAreCountedAndPaged() {
        long scope=ThreadLocalRandom.current().nextLong(100_000_000L,1_000_000_000L);
        UUID first=insert(EntitlementScopeKind.TEAM,scope,ContractStatus.ACTIVE,"ITEM_MISMATCH",false);
        UUID second=insert(EntitlementScopeKind.TEAM,scope,ContractStatus.PAST_DUE,"ITEM_NOT_FOUND",false);
        insert(EntitlementScopeKind.ORG,scope,ContractStatus.ACTIVE,"ITEM_MISMATCH",false);
        insert(EntitlementScopeKind.TEAM,scope+1,ContractStatus.ACTIVE,"ITEM_MISMATCH",false);
        insert(EntitlementScopeKind.TEAM,scope,ContractStatus.ACTIVE,null,false);
        insert(EntitlementScopeKind.TEAM,scope,ContractStatus.CANCELLED,"ITEM_MISMATCH",false);
        insert(EntitlementScopeKind.TEAM,scope,ContractStatus.ACTIVE,"ITEM_MISMATCH",true);
        var page0=holds.findForScope(EntitlementScopeKind.TEAM,scope,PageRequests.of(0,1,100));
        var page1=holds.findForScope(EntitlementScopeKind.TEAM,scope,PageRequests.of(1,1,100));
        assertThat(page0.getTotalElements()).isEqualTo(2);
        assertThat(page1.getTotalElements()).isEqualTo(2);
        assertThat(page0.getContent().getFirst().getId()).isIn(first,second);
        assertThat(page1.getContent().getFirst().getId()).isIn(first,second).isNotEqualTo(page0.getContent().getFirst().getId());
    }
    private UUID insert(EntitlementScopeKind kind,long scope,ContractStatus status,String reason,boolean deleted) {
        LocalDateTime now=LocalDateTime.now();
        return contracts.saveAndFlush(BillingContractEntity.builder().scopeKind(kind).scopeId(scope)
                .contractKind(ContractKind.PLAN).planKey("BASIC").status(status).version(0L)
                .contractedAt(now).createdAt(now).updatedAt(now).priceReconcileReason(reason)
                .priceReconcileCheckedAt(Instant.parse("2026-12-21T00:00:00Z"))
                .deletedAt(deleted ? now : null).build()).getId();
    }
}
