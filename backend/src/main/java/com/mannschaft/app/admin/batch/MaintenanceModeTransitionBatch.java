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
     * 時刻に達した予定を開始・終了し、実際に遷移させた件数（取り消した予定を含む）を返す。
     * 見送りと、ほかのサーバーが済ませた分は数えない。分散ロックで動かなかった回は null になる。
     */
    @BatchEndpoint(name = "maintenance-mode-transition", description = "メンテナンス予定を時刻どおりに毎分開始・終了する")
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると予定したメンテナンスが始まらず、終了後もサービス全体の停止が解除されない")
    @Scheduled(fixedDelay = 60_000, scheduler = MaintenanceTransitionSchedulerConfig.SCHEDULER)
    @SchedulerLock(name = "maintenanceModeTransitionBatch", lockAtLeastFor = "PT30S", lockAtMostFor = "PT2M")
    public Integer runBatch() {
        LocalDateTime now = LocalDateTime.now(wallClock);
        int transitioned = 0;
        for (Long id : scheduleService.findDueScheduleIds(now)) {
            try {
                if (scheduleService.transitionIfDue(id, now)) {
                    transitioned++;
                }
            } catch (RuntimeException e) {
                log.error("メンテナンス予定の自動遷移に失敗。次の回にやり直す: id={}", id, e);
            }
        }
        return transitioned;
    }
}
