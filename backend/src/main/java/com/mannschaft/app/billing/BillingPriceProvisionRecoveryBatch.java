package com.mannschaft.app.billing;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.paging.PageRequests;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import java.time.Clock;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 旧 worker の排出後にだけ有効にする価格準備の読み取り回収。
 * ShedLock の10分は実行時間上限ではない。期限切れ後の重複は回収側の世代と
 * heartbeat による claim と完了時の照合で排除する。OFF 時は Bean が存在せず、
 * 手動バッチにも登録されない。
 */
@Service
@ConditionalOnProperty(name = "mannschaft.billing.price-revision-heartbeat-enabled", havingValue = "true")
@Slf4j
public class BillingPriceProvisionRecoveryBatch {
    private static final int PAGE_SIZE = 10;
    private final BillingPriceVersionRepository revisions;
    private final BillingPriceProvisionRecoveryService recovery;
    private final Clock clock;
    private final boolean enabled;
    private final AtomicInteger nextPage = new AtomicInteger();

    public BillingPriceProvisionRecoveryBatch(BillingPriceVersionRepository revisions,
            BillingPriceProvisionRecoveryService recovery, @Qualifier("utcClock") Clock clock,
            @Value("${mannschaft.billing.price-revision-heartbeat-enabled:false}") boolean enabled) {
        this.revisions = revisions; this.recovery = recovery; this.clock = clock; this.enabled = enabled;
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.SKIP_WHEN_DISABLED,
            gateKeys = {"FEATURE_BILLING_PAYMENT_ENABLED", "FEATURE_EXTENDED_SCOPE_ENABLED"},
            reason = "停止中の候補は保存され、再開後に再照合する")
    @BatchEndpoint(name = "billing-price-provision-recovery", description = "価格準備を最大10件再照合する")
    @Scheduled(cron = "${mannschaft.billing.price-provision-recovery-cron:0 */5 * * * *}")
    @SchedulerLock(name = "billing_price_provision_recovery", lockAtMostFor = "PT10M")
    public void recover() {
        if (!enabled) return;
        int page = nextPage.getAndIncrement();
        var candidates = revisions.findStaleProvisioningCandidates(clock.instant().minus(recovery.staleThreshold()),
                PageRequests.of(page, PAGE_SIZE));
        if (candidates.size() < PAGE_SIZE) nextPage.set(0);
        for (var candidate : candidates) {
            try { recovery.reconcileProvision(candidate.getId(), candidate.getLockVersion(), null); }
            catch (RuntimeException e) { log.warn("価格準備の自動照合を完了できませんでした revisionId={}", candidate.getId()); }
        }
    }
}
