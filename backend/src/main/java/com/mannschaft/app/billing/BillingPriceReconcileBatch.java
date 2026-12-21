package com.mannschaft.app.billing;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.paging.PageRequests;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.UUID;

/** 初回の照合依頼と既存停止を、1回最大10件・通信中のDBロックなしで再照合する。 */
@Service
@Slf4j
@RequiredArgsConstructor
public class BillingPriceReconcileBatch {
    private static final int MAX_TARGETS_PER_RUN = 10;
    private final BillingPriceHoldQueryRepository queries;
    private final BillingContractPriceReconcileService reconcileService;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.SKIP_WHEN_DISABLED,
            gateKeys = {"FEATURE_BILLING_PAYMENT_ENABLED", "FEATURE_EXTENDED_SCOPE_ENABLED"},
            reason = "初回依頼も既存停止も契約行に保持され、再開後の先頭回に古い確認順で再取得するため閉栓中のスキップで失われない")
    @BatchEndpoint(name = "billing-price-reconcile", description = "料金の初回依頼と確認待ちを最大10件再照合する")
    @Scheduled(cron = "${mannschaft.billing.price-reconcile-cron:0 */5 * * * *}")
    @SchedulerLock(name = "billing_price_reconcile", lockAtMostFor = "PT10M")
    public void reconcileHeldPrices() {
        for (UUID contractId : queries.findReconcileTargets(PageRequests.of(0, MAX_TARGETS_PER_RUN))) {
            try {
                // MATCHED かどうかから復旧を推測しない。保護状態の変更は service のCASだけが行う。
                reconcileService.reconcile(contractId);
            } catch (RuntimeException e) {
                log.warn("料金の再照合を完了できませんでした。確認待ちは保持します contractId={}", contractId);
            }
        }
    }
}
