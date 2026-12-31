package com.mannschaft.app.billing;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.auth.dto.DeliveryUserState;
import com.mannschaft.app.auth.service.UserRewardDeliveryRunner;
import com.mannschaft.app.billing.api.BillingAccessGuard;
import com.mannschaft.app.billing.campaign.purchase.CampaignPurchaseRepository;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.paging.PageRequests;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** 開始前の共有スコープ契約で請求担当の確定した資格喪失を検出する。 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CampaignPayerEligibilityBatch {
    private final CampaignPurchaseRepository purchases;
    private final BillingContractRepository contracts;
    private final UserRewardDeliveryRunner users;
    private final BillingAccessGuard access;
    private final BillingAccessRepository billingAccessRepository;
    private final CampaignPreStartCancelService cancel;
    private final AtomicInteger nextPage = new AtomicInteger();

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS, reason = "受付停止中も既存の将来課金を残さず照合し、失効した支払担当の予約を停止するため")
    @BatchEndpoint(name = "campaign-payer-eligibility", description = "開始前契約の請求担当失効を再走査する")
    @Scheduled(cron = "${mannschaft.billing.campaign-payer-eligibility-cron:0 */5 * * * *}", zone = "Asia/Tokyo")
    @SchedulerLock(name = "campaign_payer_eligibility", lockAtMostFor = "PT10M")
    public void run() {
        var rows = purchases.findByStatusAndScopeKindInAndCancelStartedAtIsNullOrderByIdAsc(
                "APPLIED", List.of("TEAM", "ORG"), PageRequests.of(nextPage.getAndIncrement(), 50));
        if (rows.size() < 50) nextPage.set(0);
        for (var purchase : rows) {
            try {
                var contract = contracts.findByIdAndDeletedAtIsNull(purchase.getContractId()).orElse(null);
                if (contract == null || contract.getPayerUserId() == null || contract.getPspSubscriptionRef() != null
                        || contract.getCancelledAt() != null || contract.getStatus() != ContractStatus.ACTIVE) continue;
                Long payerId = contract.getPayerUserId();
                var target = users.withLockedDeliveryUser(payerId, state -> {
                    var lifecycle = state.lifecycle();
                    boolean lost = lifecycle == DeliveryUserState.Lifecycle.PURGING
                            || lifecycle == DeliveryUserState.Lifecycle.PURGED
                            || lifecycle == DeliveryUserState.Lifecycle.ABSENT;
                    if (lifecycle == DeliveryUserState.Lifecycle.ACTIVE) {
                        billingAccessRepository.lockAssignedPermissionGroups(payerId, contract.getScopeKind(), contract.getScopeId());
                        lost = !access.canManageByActorId(payerId, contract.getScopeKind(), contract.getScopeId());
                    }
                    if (!lost) return null;
                    return cancel.reserveForIneligiblePayer(contract.getId(), payerId, contract.getScopeKind(), contract.getScopeId());
                });
                if (target != null) cancel.execute(target);
            } catch (Exception ex) {
                log.warn("キャンペーン請求担当の照合を継続します purchaseId={}", purchase.getId(), ex);
            }
        }
    }
}
