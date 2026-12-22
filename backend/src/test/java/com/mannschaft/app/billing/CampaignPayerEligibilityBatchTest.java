package com.mannschaft.app.billing;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.mannschaft.app.auth.dto.DeliveryUserState;
import com.mannschaft.app.auth.service.UserRewardDeliveryRunner;
import com.mannschaft.app.billing.api.BillingAccessGuard;
import com.mannschaft.app.billing.campaign.purchase.CampaignPurchaseEntity;
import com.mannschaft.app.billing.campaign.purchase.CampaignPurchaseRepository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class CampaignPayerEligibilityBatchTest {
    @Test
    void 有効ユーザーの課金管理権限が失効したら専用操作を予約する() {
        var purchases = mock(CampaignPurchaseRepository.class);
        var contracts = mock(BillingContractRepository.class);
        var users = mock(UserRewardDeliveryRunner.class);
        var access = mock(BillingAccessGuard.class);
        var cancel = mock(CampaignPreStartCancelService.class);
        UUID id = UUID.randomUUID();
        var purchase = CampaignPurchaseEntity.builder().contractId(id).build();
        var contract = BillingContractEntity.builder().id(id).payerUserId(9L).scopeKind(EntitlementScopeKind.ORG)
                .scopeId(7L).status(ContractStatus.ACTIVE).build();
        var target = new CampaignPreStartCancelService.Target(id, "sched", "cus", java.time.Instant.now(), UUID.randomUUID());
        when(purchases.findByStatusAndScopeKindInAndCancelStartedAtIsNullOrderByIdAsc(eq("APPLIED"), any(), any())).thenReturn(List.of(purchase));
        when(contracts.findByIdAndDeletedAtIsNull(id)).thenReturn(Optional.of(contract));
        when(users.withLockedDeliveryUser(eq(9L), any())).thenAnswer(invocation -> {
            Function<DeliveryUserState, ?> fn = invocation.getArgument(1);
            return fn.apply(new DeliveryUserState(DeliveryUserState.Lifecycle.ACTIVE, null));
        });
        when(access.canManageByActorId(9L, EntitlementScopeKind.ORG, 7L)).thenReturn(false);
        when(cancel.reserveForIneligiblePayer(id, 9L, EntitlementScopeKind.ORG, 7L)).thenReturn(target);
        new CampaignPayerEligibilityBatch(purchases, contracts, users, access, mock(BillingAccessRepository.class), cancel).run();
        verify(cancel).execute(target);
    }

    @Test
    void 可逆の退会申請中は開始前契約を自動取消しない() {
        var purchases = mock(CampaignPurchaseRepository.class);
        var contracts = mock(BillingContractRepository.class);
        var users = mock(UserRewardDeliveryRunner.class);
        var access = mock(BillingAccessGuard.class);
        var cancel = mock(CampaignPreStartCancelService.class);
        UUID id = UUID.randomUUID();
        var purchase = CampaignPurchaseEntity.builder().contractId(id).build();
        var contract = BillingContractEntity.builder().id(id).payerUserId(9L).scopeKind(EntitlementScopeKind.TEAM)
                .scopeId(7L).status(ContractStatus.ACTIVE).build();
        when(purchases.findByStatusAndScopeKindInAndCancelStartedAtIsNullOrderByIdAsc(eq("APPLIED"), any(), any()))
                .thenReturn(List.of(purchase));
        when(contracts.findByIdAndDeletedAtIsNull(id)).thenReturn(Optional.of(contract));
        when(users.withLockedDeliveryUser(eq(9L), any())).thenAnswer(invocation -> {
            Function<DeliveryUserState, ?> fn = invocation.getArgument(1);
            return fn.apply(new DeliveryUserState(DeliveryUserState.Lifecycle.WITHDRAWAL, UUID.randomUUID()));
        });
        new CampaignPayerEligibilityBatch(purchases, contracts, users, access, mock(BillingAccessRepository.class), cancel).run();
        verifyNoInteractions(cancel, access);
    }
}
