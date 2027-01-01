package com.mannschaft.app.webhook.batch;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.batch.BatchEndpointExempt;
import com.mannschaft.app.webhook.repository.WebhookDeliveryLogQueryRepository;
import com.mannschaft.app.webhook.service.WebhookDeliveryDispatcher;
import com.mannschaft.app.webhook.service.WebhookDeliveryStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/** 送信 Webhook の定期処理（送信の起動・止まった送信の回収・古い配信ログの掃除）。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WebhookDeliveryBatch {

    /** 配信ログの保存期間。 */
    static final Duration RETENTION = Duration.ofDays(30);
    static final int PURGE_BATCH_SIZE = 1000;

    private final WebhookDeliveryDispatcher dispatcher;
    private final WebhookDeliveryStore store;
    private final WebhookDeliveryLogQueryRepository logQueryRepository;
    private final Clock clock;

    /**
     * 送信時刻の来た再送と、起こしを取りこぼした行の送信を始める（5秒ごと）。
     *
     * <p>ここでは専用プールに渡すだけで、送信は待たない。複数台で同時に動いても、行は {@code SKIP LOCKED} で
     * 分け合うので二重には送らない。進み具合は配信ログの行（状態・再送回数・次の送信時刻）に残る。</p>
     */
    @BatchEndpointExempt("5 秒間隔（日次 17,280 回）で、平常時はほぼ毎回送信待ち0件で終わるため、実行履歴を書くと"
            + "日次・月次バッチの記録が埋没する。進捗は配信ログの行（delivery_status・next_attempt_at）が記録")
    @Scheduled(fixedDelay = 5000)
    @SchedulerLock(name = "webhookDeliveryPoll", lockAtMostFor = "PT1M", lockAtLeastFor = "PT1S")
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.SKIP_WHEN_DISABLED,
            gateKeys = {"FEATURE_WEBHOOK_SYNC_ENABLED", "FEATURE_EXTENDED_SCOPE_ENABLED"},
            reason = "送信 Webhook は先行リリースの範囲外なので閉鎖中は送らない。待ち行は残り、24時間以内に再開すれば送られる")
    public void poll() {
        dispatcher.start();
    }

    /** 送信中のまま2分を過ぎた行を送信待ちに戻す（毎分）。 */
    @Scheduled(cron = "0 * * * * *")
    @SchedulerLock(name = "webhookDeliveryStuckRecovery", lockAtMostFor = "PT3M", lockAtLeastFor = "PT5S")
    @BatchEndpoint(name = "webhook-delivery-stuck-recovery",
            description = "送信中のまま2分を超えて止まった送信Webhookの行を送信待ちに戻す（毎分）")
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.SKIP_WHEN_DISABLED,
            gateKeys = {"FEATURE_WEBHOOK_SYNC_ENABLED", "FEATURE_EXTENDED_SCOPE_ENABLED"},
            reason = "閉鎖中は送信も止まるので戻す必要が無い。再開後の最初の実行で戻り、行は失われない")
    public Integer recoverStuck() {
        int released = store.releaseExpiredClaims(Instant.now(clock));
        if (released > 0) {
            log.warn("送信中のまま止まった Webhook を送信待ちに戻した: {} 件", released);
        }
        return released;
    }

    /** 作成から30日を過ぎた配信ログを、少しずつ消す（日次）。 */
    @Scheduled(cron = "0 25 4 * * *")
    @SchedulerLock(name = "webhookDeliveryLogPurge", lockAtMostFor = "PT30M", lockAtLeastFor = "PT1M")
    @BatchEndpoint(name = "webhook-delivery-log-purge",
            description = "作成から30日を過ぎた送信Webhookの配信ログを削除する（日次 04:25）")
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.SKIP_WHEN_DISABLED,
            gateKeys = {"FEATURE_WEBHOOK_SYNC_ENABLED", "FEATURE_EXTENDED_SCOPE_ENABLED"},
            reason = "閉鎖中は配信ログが増えないので掃除も要らない。再開後の最初の実行でまとめて消える")
    public Integer purgeOldLogs() {
        Instant threshold = Instant.now(clock).minus(RETENTION);
        int total = 0;
        int deleted;
        do {
            deleted = logQueryRepository.deleteOlderThan(threshold, PURGE_BATCH_SIZE);
            total += deleted;
        } while (deleted == PURGE_BATCH_SIZE);
        if (total > 0) {
            log.info("保存期間を過ぎた Webhook の配信ログを削除: {} 件", total);
        }
        return total;
    }
}
