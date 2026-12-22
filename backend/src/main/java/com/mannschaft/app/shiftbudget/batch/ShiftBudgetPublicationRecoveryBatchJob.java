package com.mannschaft.app.shiftbudget.batch;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationCoordinator;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationCoordinator.RecoveryCursor;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationCoordinator.RecoveryPage;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 停止した公開予算試行を回収し、永続済みの終端に対応するシフト予約を解放する。 */
@Component
@RequiredArgsConstructor
public class ShiftBudgetPublicationRecoveryBatchJob {

    private static final Duration STALE_AFTER = Duration.ofMinutes(5);
    private static final int PAGE_SIZE = 25;
    private static final int MAX_PAGES_PER_RUN = 2;

    private final ShiftBudgetPublicationCoordinator coordinator;
    private final Clock clock;

    // 走査効率のための位置だけを保持する。予約・終端の正本はDBで、新しいプロセスは先頭から回収できる。
    private RecoveryCursor continuation;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "新規予約の受付を止めた後も、DBに残る予約を回収しないとシフトの公開変更・アーカイブ・削除を妨げる")
    @BatchEndpoint(name = "shiftbudget-publication-recovery", description = "公開予算の停止試行と未解放予約を毎分回収する")
    @Scheduled(cron = "0 * * * * ?", zone = "Asia/Tokyo")
    @SchedulerLock(name = "ShiftBudgetPublicationRecoveryBatchJob", lockAtMostFor = "10m", lockAtLeastFor = "30s")
    public synchronized void run() {
        List<RuntimeException> failures = new ArrayList<>();
        for (int pageIndex = 0; pageIndex < MAX_PAGES_PER_RUN; pageIndex++) {
            RecoveryPage page;
            try {
                page = continuation == null ? coordinator.recoverPage(clock.instant().minus(STALE_AFTER), PAGE_SIZE)
                        : coordinator.recoverPage(continuation, PAGE_SIZE);
            } catch (RuntimeException failure) {
                // ページ結果がなければ位置を進めない。次回は同じページから冪等にやり直す。
                failures.add(failure);
                break;
            }
            continuation = page.next().orElse(null);
            failures.addAll(page.failures());
            if (continuation == null) {
                break;
            }
        }
        if (!failures.isEmpty()) {
            // 進んだ位置を保持したまま BatchEndpoint の既存の失敗記録へ返す。
            var failure = new IllegalStateException("公開予算の予約回復に失敗しました（%d件）".formatted(failures.size()),
                    failures.getFirst());
            failures.stream().skip(1).forEach(failure::addSuppressed);
            throw failure;
        }
    }
}
