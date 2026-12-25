package com.mannschaft.app.admin.batch;

import com.mannschaft.app.admin.service.MaintenanceScheduleService;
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
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * メンテナンス予定の自動開始・自動終了（F10.1）。1件ずつ別の取引で処理し、失敗した予定は次の回にやり直す。
 * ほかの定期実行に待たされないよう、{@link MaintenanceTransitionSchedulerConfig} の専用スレッドで動く。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MaintenanceModeTransitionBatch {

    private final MaintenanceScheduleService scheduleService;

    /** 予定の日時は JST の壁時計で保持されるため、壁時計で比べる。「いま」はここからだけ得る。 */
    @Qualifier("wallClock")
    private final Clock wallClock;

    /**
     * 前の回までに失敗し、まだ処理できていない予定。毎分の失敗を毎回通知しないために覚える。
     * このサーバーのメモリだけに持つので、再起動やほかのサーバーへの交代の後は、同じ失敗をもう一度通知する。
     */
    private final Set<Long> failingIds = ConcurrentHashMap.newKeySet();

    /**
     * 時刻に達した予定を開始・終了し、実際に遷移させた件数（取り消した予定を含む）を返す。
     * 見送りと、ほかのサーバーが済ませた分は数えない。分散ロックで動かなかった回は null になる。
     *
     * <p>1件が失敗しても残りを処理する。新しく失敗し始めた予定があれば、全件を処理した後に例外を投げ、
     * バッチの失敗として履歴と運営者への通知に載せる。失敗し続けている間はログだけに残す。</p>
     *
     * @throws IllegalStateException 新しく失敗し始めた予定がある
     */
    @BatchEndpoint(name = "maintenance-mode-transition", description = "メンテナンス予定を時刻どおりに毎分開始・終了する")
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると予定したメンテナンスが始まらず、終了後もサービス全体の停止が解除されない")
    @Scheduled(fixedDelay = 60_000, scheduler = MaintenanceTransitionSchedulerConfig.SCHEDULER)
    @SchedulerLock(name = "maintenanceModeTransitionBatch", lockAtLeastFor = "PT30S", lockAtMostFor = "PT2M")
    public Integer runBatch() {
        LocalDateTime now = LocalDateTime.now(wallClock);
        List<Long> dueIds = scheduleService.findDueScheduleIds(now);
        failingIds.retainAll(dueIds);

        int transitioned = 0;
        Map<Long, RuntimeException> newFailures = new LinkedHashMap<>();
        for (Long id : dueIds) {
            try {
                if (scheduleService.transitionIfDue(id, now)) {
                    transitioned++;
                }
                failingIds.remove(id);
            } catch (RuntimeException e) {
                log.error("メンテナンス予定の自動遷移に失敗。次の回にやり直す: id={}", id, e);
                if (failingIds.add(id)) {
                    newFailures.put(id, e);
                }
            }
        }
        if (!newFailures.isEmpty()) {
            throw failureOf(newFailures);
        }
        return transitioned;
    }

    private static IllegalStateException failureOf(Map<Long, RuntimeException> failures) {
        Iterator<RuntimeException> causes = failures.values().iterator();
        IllegalStateException failure = new IllegalStateException(
                "メンテナンス予定の自動遷移に失敗しました。次の回にやり直します: scheduleIds=" + failures.keySet(), causes.next());
        causes.forEachRemaining(failure::addSuppressed);
        return failure;
    }
}
