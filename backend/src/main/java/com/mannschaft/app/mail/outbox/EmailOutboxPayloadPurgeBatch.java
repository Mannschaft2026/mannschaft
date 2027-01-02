package com.mannschaft.app.mail.outbox;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDateTime;

/**
 * CMP-261230-1648: 作成から30日を過ぎた行の payload_json（再設定 URL・OTP 等の秘密を含む本文変数）を消すバッチ
 * (F09.18 設計書 §9.1)。状態は変えない。
 *
 * <p>ロック保持と undo の肥大を避けるため {@link #BATCH_SIZE} 件ずつ区切り、区切りごとに別トランザクションで
 * コミットしながら対象が無くなるまで繰り返す（{@code purge()} 自体にはトランザクションを張らない）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EmailOutboxPayloadPurgeBatch {

    /** 1 回の UPDATE で消す最大件数。 */
    public static final int BATCH_SIZE = 500;

    private static final int RETENTION_DAYS = 30;

    private final EmailOutboxRepository repository;
    @Qualifier("wallClock")
    private final Clock clock;

    /** 毎日 03:00 JST に実行する。 */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると再設定URL・OTP等の秘密を含む本文変数が保持期間を超えて残り続ける")
    @Scheduled(cron = "0 0 3 * * *", zone = "Asia/Tokyo")
    @SchedulerLock(
            name = "emailOutboxPayloadPurge",
            lockAtMostFor = "PT1H",
            lockAtLeastFor = "PT10S"
    )
    @BatchEndpoint(name = "email-outbox-payload-purge",
            description = "作成から30日を過ぎたメール送信キューの本文変数を消去する（毎日3:00）")
    public void purge() {
        LocalDateTime threshold = LocalDateTime.now(clock).minusDays(RETENTION_DAYS);
        int total = 0;
        int purged;
        do {
            purged = repository.purgePayloadBefore(threshold, BATCH_SIZE);
            total += purged;
        } while (purged == BATCH_SIZE);
        if (total > 0) {
            log.info("Purged payload_json of {} email_outbox rows (threshold={})", total, threshold);
        }
    }
}
