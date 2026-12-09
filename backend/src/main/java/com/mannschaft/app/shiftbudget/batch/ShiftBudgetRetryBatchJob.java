package com.mannschaft.app.shiftbudget.batch;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventStatus;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.shiftbudget.ShiftBudgetErrorCode;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetFailedEventEntity;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetFailedEventRepository;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetRetryExecutor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * F08.7 Phase 10-β: 失敗イベントリトライバッチ。
 *
 * <p>15 分毎に PENDING / RETRYING ステータスを retry_count &lt; 3 で再実行する。
 * 3 回失敗で EXHAUSTED に遷移し、以降はバッチからは拾わない（管理 API で個別対応）。</p>
 *
 * <p>{@code feature.shift-budget.retry-batch-enabled=true} で有効化（default false、
 * 9-δ {@code monthly-close-cron-enabled} と同じ慎重運用）。</p>
 *
 * <p>ShedLock により複数インスタンス環境でも 1 回だけ実行されることを保証する。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "feature.shift-budget", name = "retry-batch-enabled",
        havingValue = "true")
public class ShiftBudgetRetryBatchJob {

    /** 1 バッチあたりの最大処理件数（過大バッチで他 API を圧迫しないよう制限）。 */
    private static final int BATCH_SIZE = 100;

    /** 最終リトライから次回再実行までの最低間隔（バックオフ）。 */
    private static final java.time.Duration RETRY_INTERVAL = java.time.Duration.ofMinutes(10);

    private final ShiftBudgetFailedEventRepository repository;
    private final ShiftBudgetRetryExecutor executor;

    /**
     * 15 分毎に実行する。
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.SKIP_WHEN_DISABLED,
            gateKeys = {"FEATURE_SHIFT_ENABLED", "FEATURE_EXTENDED_SCOPE_ENABLED"},
            reason = "リトライ対象は failed_events として DB に永続化済みで消えず、外部資源の失効期限も持たないため、止めても再開後に同じ行を最大 3 回まで拾い直せる")
    @BatchEndpoint(name = "shiftbudget-failed-event-retry", description = "失敗したシフト予算イベントを 15 分毎に最大 3 回までリトライする")
    @Scheduled(cron = "0 */15 * * * ?", zone = "Asia/Tokyo")
    @SchedulerLock(name = "ShiftBudgetRetryBatchJob",
            lockAtMostFor = "30m", lockAtLeastFor = "1m")
    public void run() {
        LocalDateTime threshold = LocalDateTime.now().minus(RETRY_INTERVAL);
        log.info("F08.7 リトライバッチ起動: threshold={}", threshold);

        List<ShiftBudgetFailedEventEntity> targets = repository.findRetryablePending(
                List.of(ShiftBudgetFailedEventStatus.PENDING,
                        ShiftBudgetFailedEventStatus.RETRYING),
                threshold,
                PageRequest.of(0, BATCH_SIZE));

        int successCount = 0;
        int failedCount = 0;
        int exhaustedCount = 0;
        int skippedCount = 0;
        for (ShiftBudgetFailedEventEntity entity : targets) {
            try {
                if (ShiftBudgetRetryExecutor.mustRetireFromBatch(entity)) {
                    if (executor.retireBatchCandidate(entity)) {
                        exhaustedCount++;
                    } else {
                        skippedCount++;
                    }
                } else if (executor.execute(entity)) {
                    successCount++;
                } else if (entity.getRetryCount() != null
                        && entity.getRetryCount() >= ShiftBudgetRetryExecutor.MAX_RETRY - 1) {
                    // executorは同じ世代であることを確認してから1回だけ試行する。
                    exhaustedCount++;
                } else {
                    failedCount++;
                }
            } catch (Exception e) {
                if (e instanceof BusinessException business
                        && (business.getErrorCode() == ShiftBudgetErrorCode.FAILED_EVENT_NOT_RETRIABLE
                            || business.getErrorCode() == ShiftBudgetErrorCode.FAILED_EVENT_NOT_FOUND)) {
                    skippedCount++;
                    continue;
                }
                // executor 自体の例外（DB 接続喪失など）— 1 件失敗で全体を止めない
                log.error("F08.7 リトライバッチ: executor 例外（処理継続）: id={}",
                        entity.getId(), e);
                failedCount++;
            }
        }

        log.info("F08.7 リトライバッチ完了: 対象={}, 成功={}, 失敗={}, EXHAUSTED={}, スキップ={}",
                targets.size(), successCount, failedCount, exhaustedCount, skippedCount);
    }
}
