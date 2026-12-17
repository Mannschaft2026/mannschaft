package com.mannschaft.app.shift.event;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.todo.service.ShiftScheduleTodoArchiveService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * シフト表のアーカイブ解除時、アーカイブで取り消した ToDo を OPEN に戻すリスナー（CMP-261203-1211 PR-2）。
 * {@link ShiftArchivedToTodoCancelListener} と対になる。
 *
 * <p>再開そのものは ToDo ドメインの {@link ShiftScheduleTodoArchiveService#reopenForUnarchivedSchedule} が行う
 * （理由 {@code SHIFT_ARCHIVED} で取り消したもの・いまも担当で枠が終わっていないものだけ・シフト表がいまも PUBLISHED の
 * ときだけ）。本リスナーはそれを呼ぶだけで、トランザクションは呼び出し先の Service に閉じる。シフトドメインは ToDo の
 * Repository・Entity を参照しない（番人 {@code ShiftTodoCreationBoundaryArchTest}）。</p>
 *
 * <p>失敗・取りこぼし（非同期プールの溢れ・機能停止中の脱落）は、予算消化の整合バッチ
 * （{@code ShiftBudgetConsumptionReconcileBatchService#reconcileShiftTodosOfUnarchivedSchedules}）が同じ述語で拾い直す。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ShiftUnarchivedToTodoReopenListener {

    private final ShiftScheduleTodoArchiveService archiveService;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.DROP_WHEN_DISABLED,
            gateKeys = "FEATURE_SHIFT_ENABLED",
            reason = "対になる ShiftArchivedToTodoCancelListener と同じキーで止まる。脱落しても ToDo は CANCELLED のまま残るだけで壊れず、再開後の整合バッチが「PUBLISHED のシフト表の、アーカイブで取り消された ToDo」という同じ状態条件から拾い直す")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onShiftUnarchived(ShiftUnarchivedEvent event) {
        try {
            int count = archiveService.reopenForUnarchivedSchedule(event.getScheduleId());
            log.info("ShiftUnarchivedEvent 処理完了: scheduleId={}, reopened={}", event.getScheduleId(), count);
        } catch (Exception e) {
            log.error("ShiftUnarchivedEvent 処理失敗（整合バッチが拾い直す）: scheduleId={}", event.getScheduleId(), e);
        }
    }
}
