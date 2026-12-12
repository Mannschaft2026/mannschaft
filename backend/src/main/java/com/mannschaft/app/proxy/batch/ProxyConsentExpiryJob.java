package com.mannschaft.app.proxy.batch;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.proxy.service.ProxyConsentLifecycleService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 代理入力同意書の有効期限切れ自動失効バッチ（F14.1 Phase 13-β）。
 * 日次 02:00 JST に実行し、effective_until &lt; TODAY の同意書を AUTO_BY_TENURE_END で失効させる。
 *
 * <p>先行リリース（陣 A3-6）で proxy は範囲内へ編入したため、閉鎖キー {@code FEATURE_EXTENDED_SCOPE_ENABLED} では止めない
 * （機能別キー {@code FEATURE_SUCCESSION_PROXY_ENABLED} が無効なときだけ止まる）。</p>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ProxyConsentExpiryJob {

    private final ProxyConsentLifecycleService lifecycleService;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.SKIP_WHEN_DISABLED,
            gateKeys = "FEATURE_SUCCESSION_PROXY_ENABLED",
            reason = "代理入力の行使時に ProxyInputContextFilter が findValidConsent で有効期限（effective_until >= 今日）を毎回検証するため、"
                    + "止めている間も期限切れの同意書は行使されず、再開後に有効期限条件で失効し直せる")
    @BatchEndpoint(name = "proxy-consent-expiry-daily", description = "代理入力同意書の有効期限切れを毎日 02:00 に AUTO_BY_TENURE_END で失効する")
    @Scheduled(cron = "0 0 2 * * *", zone = "Asia/Tokyo")
    @SchedulerLock(name = "ProxyConsentExpiryJob", lockAtMostFor = "10m", lockAtLeastFor = "1m")
    public void run() {
        log.info("ProxyConsentExpiryJob 開始");
        int count = lifecycleService.expireOutdatedConsents();
        log.info("ProxyConsentExpiryJob 完了: {}件を失効", count);
    }
}
