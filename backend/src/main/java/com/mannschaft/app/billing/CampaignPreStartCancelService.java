package com.mannschaft.app.billing;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.billing.campaign.purchase.CampaignPurchaseRepository;
import com.mannschaft.app.billing.campaign.stripe.CampaignStripeSchedule;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.paging.PageRequests;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import lombok.extern.slf4j.Slf4j;

/** 初回支払済み・更新開始前の解約。外部不明時は操作を検疫して保持する。 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CampaignPreStartCancelService {
    private final CampaignPurchaseRepository purchases;
    private final BillingContractRepository contracts;
    private final BillingContractOperationSagaService saga;
    private final BillingContractOperationRepository operations;
    private final BillingContractCancelService cancelService;
    private final BillingContractService contractService;
    private final CampaignStripeSchedule stripe;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final java.util.concurrent.atomic.AtomicInteger recoveryPage = new java.util.concurrent.atomic.AtomicInteger();

    public record Target(UUID contractId, String schedule, String customer, Instant end, UUID operationId) {}

    /** 退会の一括消去前に、開始前の外部課金を確認して停止する。 */
    public boolean cancelUserSchedulesForPurge(Long userId) {
        boolean confirmed = true;
        for (var purchase : purchases.findByScopeKindAndScopeId("USER", userId)) {
            if (java.util.List.of("QUOTED", "RESERVED", "CONFIRMED", "REVIEW").contains(purchase.getStatus())) {
                confirmed = false;
                continue;
            }
            if (!"APPLIED".equals(purchase.getStatus())) continue;
            try {
                var contract = contracts.findByIdAndDeletedAtIsNull(purchase.getContractId()).orElseThrow();
                if (contract.getScopeKind() != EntitlementScopeKind.USER || !userId.equals(contract.getScopeId())
                        || purchase.getStripeScheduleId() == null || contract.getPspCustomerRef() == null) {
                    confirmed = false;
                    continue;
                }
                var facts = stripe.retrieveSchedule(purchase.getStripeScheduleId());
                if ("released".equals(facts.status()) && contract.getPspSubscriptionRef() != null
                        && contract.getPspSubscriptionRef().equals(facts.subscription())
                        && contract.getPspCustomerRef().equals(facts.customer())) {
                    // 通常 purge が該当 subscription を即時解約する。
                    continue;
                }
                facts = stripe.cancelForPurge(purchase.getStripeScheduleId(), contract.getPspCustomerRef(),
                        "campaign-purge-" + purchase.getId());
                if (!"canceled".equals(facts.status())) confirmed = false;
            } catch (Exception ex) {
                confirmed = false;
                log.warn("退会時のキャンペーン課金停止を確認できません purchaseId={}", purchase.getId(), ex);
            }
        }
        return confirmed;
    }

    /** 外部で取消済みと確認できた操作だけを回収する。 */
    @BackgroundFeaturePolicy(
            mode = BackgroundFeatureMode.ALWAYS,
            reason = "新規受付の停止中も既存の解約操作を照合し、外部決済の取消状態を確定するため")
    @BatchEndpoint(name = "campaign-cancel-recovery",
            description = "開始前キャンペーン解約の外部状態を照合する")
    @Scheduled(cron = "${mannschaft.billing.campaign-cancel-recovery-cron:0 */5 * * * *}", zone = "Asia/Tokyo")
    @SchedulerLock(name = "campaign_cancel_recovery", lockAtMostFor = "PT10M")
    public void recoverPending() {
        int page = recoveryPage.getAndIncrement();
        var pending = purchases.findByCancelStartedAtIsNotNullAndCancelConfirmedAtIsNullOrderByCancelStartedAtAscIdAsc(PageRequests.of(page, 100));
        if (pending.size() < 100) recoveryPage.set(0);
        for (var purchase : pending) {
            if (purchase.getCancelStartedAt().isAfter(clock.instant().minusSeconds(600))) continue;
            try {
                var contract = contracts.findByIdAndDeletedAtIsNull(purchase.getContractId()).orElseThrow();
                var facts = stripe.retrieveSchedule(purchase.getStripeScheduleId());
                if (!java.util.Objects.equals(facts.customer(), contract.getPspCustomerRef())
                        || purchase.getCancelOperationId() == null || contract.getCurrentPeriodEnd() == null) continue;
                var end = contract.getCurrentPeriodEnd();
                UUID operationId = purchase.getCancelOperationId();
                UUID contractId = purchase.getContractId();
                var operation = operations.findByIdAndDeletedAtIsNull(operationId).orElseThrow();
                if (!contractId.equals(operation.getContractId()) || operation.getKind() != BillingOperationKind.CANCEL) continue;
                if ("active".equals(facts.status()) && operation.getActorKind() == BillingOperationActorKind.SYSTEM) {
                    if (operation.getStatus() == BillingOperationStatus.CREATED) saga.markCallingStripe(operationId);
                    else if (operation.getStatus() != BillingOperationStatus.CALLING_STRIPE
                            && operation.getStatus() != BillingOperationStatus.RECONCILIATION_REQUIRED) continue;
                    stripe.stopActiveAtPeriodEnd(purchase.getStripeScheduleId(), contract.getPspCustomerRef(),
                            purchase.getOperationKey(), operationId + ":active-stop");
                    saga.applyAndFinalize(operationId, () -> {
                        var locked = purchases.findByContractIdForUpdate(contractId).orElseThrow();
                        if (!operationId.equals(locked.getCancelOperationId())) throw new IllegalStateException("解約操作が一致しません");
                        contractService.recordCampaignSystemStop(contractId, contract.getPspCustomerRef());
                        locked.confirmCancel(clock.instant());
                        purchases.save(locked);
                        return cancelService.viewOf(contractId);
                    }, () -> cancelService.viewOf(contractId));
                    continue;
                }
                if ("not_started".equals(facts.status())) {
                    if (operation.getStatus() == BillingOperationStatus.CREATED) saga.markCallingStripe(operationId);
                    else if (operation.getStatus() != BillingOperationStatus.CALLING_STRIPE
                            && operation.getStatus() != BillingOperationStatus.RECONCILIATION_REQUIRED) continue;
                    facts = stripe.cancelPendingSchedule(purchase.getStripeScheduleId(), contract.getPspCustomerRef(),
                            end.atZone(clock.getZone()).toInstant(), operationId.toString());
                } else if (operation.getStatus() == BillingOperationStatus.CREATED) {
                    continue;
                }
                if (!"canceled".equals(facts.status())) continue;
                saga.applyAndFinalize(operationId, () -> {
                    var locked = purchases.findByContractIdForUpdate(contractId).orElseThrow();
                    if (!operationId.equals(locked.getCancelOperationId())) throw new IllegalStateException("解約操作が一致しません");
                    locked.confirmCancel(clock.instant());
                    purchases.save(locked);
                    return cancelService.applyRecoveredCancel(contractId, end);
                }, () -> cancelService.viewOf(contractId));
            } catch (Exception ex) {
                log.warn("キャンペーン解約の照合を継続します purchaseId={}", purchase.getId(), ex);
            }
        }
    }

    public BillingContractCancelService.CancelView cancel(UUID contractId, Long version, Long actorId) {
        Target target = reserve(contractId, version, actorId, null, null, null);
        return execute(target);
    }

    /** 呼出元が payer の users 行をロックし資格を検証した transaction 内で予約する。 */
    public Target reserveForIneligiblePayer(UUID contractId, Long expectedPayerId,
            EntitlementScopeKind expectedScope, Long expectedScopeId) {
        return reserve(contractId, null, null, expectedPayerId, expectedScope, expectedScopeId);
    }

    private Target reserve(UUID contractId, Long version, Long actorId, Long expectedPayerId,
            EntitlementScopeKind expectedScope, Long expectedScopeId) {
        return transactionTemplate.execute(tx -> {
                var purchase = purchases.findByContractIdForUpdate(contractId).orElseThrow();
                var reservation = saga.reserve(new BillingContractOperationSagaService.ReserveCommand(contractId,
                        BillingOperationKind.CANCEL, version,
                        expectedPayerId == null ? BillingOperationActorKind.USER : BillingOperationActorKind.SYSTEM,
                        actorId, null));
                UUID operationId = reservation.operationId();
                var contract = contracts.findByIdForUpdate(contractId).orElseThrow();
                if (!"APPLIED".equals(purchase.getStatus()) || purchase.getStripeScheduleId() == null
                        || contract.getStatus() != ContractStatus.ACTIVE || contract.getCancelledAt() != null
                        || contract.getPspSubscriptionRef() != null || contract.getPspCustomerRef() == null
                        || contract.getCurrentPeriodEnd() == null
                        || (expectedPayerId != null && (!expectedPayerId.equals(contract.getPayerUserId())
                            || contract.getScopeKind() == EntitlementScopeKind.USER
                            || contract.getScopeKind() != expectedScope
                            || !java.util.Objects.equals(contract.getScopeId(), expectedScopeId)))) {
                    throw new BusinessException(EntitlementErrorCode.CHANGE_CONFLICT);
                }
                purchase.startCancel(clock.instant(), operationId);
                purchases.save(purchase);
                return new Target(contractId, purchase.getStripeScheduleId(), contract.getPspCustomerRef(),
                        contract.getCurrentPeriodEnd().atZone(clock.getZone()).toInstant(), operationId);
            });
    }

    /** 予約を commit した後、外部停止を実行する。 */
    public BillingContractCancelService.CancelView execute(Target target) {
        UUID contractId = target.contractId();
        UUID operationId = target.operationId();
        saga.markCallingStripe(operationId);
        try {
            stripe.cancelPendingSchedule(target.schedule(), target.customer(), target.end(), operationId.toString());
        } catch (Exception ex) {
            saga.quarantine(operationId, "CAMPAIGN_CANCEL_UNCERTAIN");
            throw new BusinessException(EntitlementErrorCode.STRIPE_UNAVAILABLE, ex);
        }
        return saga.applyAndFinalize(operationId, () -> {
            var purchase = purchases.findByContractIdForUpdate(contractId).orElseThrow();
            if (!operationId.equals(purchase.getCancelOperationId())) throw new IllegalStateException("解約操作が一致しません");
            purchase.confirmCancel(clock.instant());
            purchases.save(purchase);
            return cancelService.applyRecoveredCancel(contractId,
                    java.time.LocalDateTime.ofInstant(target.end(), clock.getZone()));
        }, () -> cancelService.viewOf(contractId));
    }
}
