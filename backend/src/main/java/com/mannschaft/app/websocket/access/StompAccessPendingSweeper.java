package com.mannschaft.app.websocket.access;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Valkey に残った期限切れの「失効処理中」の印を定期的に回収する（relay 有効時だけ。CMP-261124-0159 PR-WS）。
 *
 * <p>印は後続の失効処理（{@code beginPending} / {@code endPending}）の中でも掃除するが、その後に失効処理が来ないキーには
 * 期限切れの印が残り続ける（数えはしないが消えない）。SCAN で小分けに走査して取り除く。取り除くのは Valkey の時計で
 * 期限を過ぎた要素だけなので、複数ノードで重なっても結果は同じ（冪等）。重複実行を避けるため分散排他も付ける。</p>
 */
@Slf4j
public class StompAccessPendingSweeper {

    /** 1 回の SCAN で返させる目安の件数。 */
    static final int SCAN_COUNT = 200;

    /** 1 回の回収で走査する印キーの上限（キーはチーム・組織・チャンネル・試合の数まで）。 */
    static final int MAX_KEYS_PER_RUN = 20_000;

    private final ValkeyStompAccessGenerationStore store;

    public StompAccessPendingSweeper(ValkeyStompAccessGenerationStore store) {
        this.store = store;
    }

    /**
     * 期限切れの印を回収する（10 分ごと）。
     *
     * <p>多重実行しても安全（期限切れの要素だけを取り除く）。回収できなくても印は期限切れとして数えられないため、
     * 配信には影響しない（Valkey のメモリだけの問題）。</p>
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "WebSocket の受信資格の失効処理中の印のうち期限切れのものを Valkey から回収する。機能の開閉と無関係に溜まり続けるため常時実行する")
    @BatchEndpoint(name = "websocket-access-pending-sweep", description = "WebSocket の受信資格の期限切れの失効処理中の印を Valkey から回収する")
    @Scheduled(fixedDelay = 600_000L, initialDelay = 600_000L)
    @SchedulerLock(name = "websocketAccessPendingSweep", lockAtMostFor = "PT15M", lockAtLeastFor = "PT0S")
    public void sweep() {
        long removed = store.sweepExpiredPending(SCAN_COUNT, MAX_KEYS_PER_RUN);
        if (removed > 0) {
            log.info("WebSocket 失効処理中の印の期限切れを回収: removed={}", removed);
        }
    }
}
