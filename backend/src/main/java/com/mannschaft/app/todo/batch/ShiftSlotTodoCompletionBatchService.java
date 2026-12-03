package com.mannschaft.app.todo.batch;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.todo.repository.TodoRepository;
import com.mannschaft.app.todo.service.ShiftSlotWorkTime;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;

/**
 * シフト枠連動の個人 ToDo の自動完了バッチ（CMP-261202-1548）。
 *
 * <p>勤務の終了時刻（{@code ends_next_day} なら翌日。JST）を過ぎた OPEN / IN_PROGRESS のシフト ToDo を COMPLETED にする
 * （マスター裁定 R1。15 分間隔）。{@code completed_at} は実行時刻、{@code completed_by} は NULL（システムによる完了）。
 * 完了は条件付き UPDATE（{@link TodoRepository#completeShiftSlotTodoIfOpen}）で、いまも未完了・未削除のときだけ変える
 * （{@code TodoEntity} に {@code @Version} が無く、読んでから save すると本人の同時操作を書き戻すため）。イベント・通知・
 * 監査ログは発行しない（自動完了が通知を発火しない）。取消済み・論理削除済み・本人が完了済みのものは変えない。</p>
 *
 * <p>担当者行の無い既存のシフト ToDo の補正は、15 分ごとの全件走査を避けるため一回きりの Flyway
 * （{@code V279.20261203043714__backfill_shift_todo_completion_and_assignees.sql}）に移した（検分 中3）。</p>
 *
 * <p>終了判定は {@link ShiftSlotWorkTime#hasEnded}（Hibernate 経由の {@code LocalTime}）に揃え、生 SQL で時刻を
 * 比べない（{@code hibernate.jdbc.time_zone=UTC} のため生の列値は 9 時間ずれる）。SQL は勤務日の粗い絞り込みと
 * 状態・論理削除の条件だけ。1 件ごとに独立した TX（{@code REQUIRES_NEW}）で処理し、1 件の失敗で他を止めない。</p>
 *
 * <p><b>ドメイン越境について</b>: 枠の勤務時刻は shift の表にあるため、{@link TodoRepository} の native SQL が
 * shift_slots を読み取りだけで JOIN する（書き込みは自ドメインの ToDo のみ）。</p>
 */
@Slf4j
@Service
public class ShiftSlotTodoCompletionBatchService {

    /** 1 回の実行で扱う件数の上限（残りは次回が拾う）。 */
    static final int BATCH_LIMIT = 500;

    /** 候補の取得 1 ページの件数（ID の昇順に走査する）。 */
    private static final int PAGE_SIZE = 500;

    private final TodoRepository todoRepository;
    private final Clock clock;
    private final TransactionTemplate requiresNewTx;

    public ShiftSlotTodoCompletionBatchService(TodoRepository todoRepository,
                                               PlatformTransactionManager txManager,
                                               Clock clock) {
        this.todoRepository = todoRepository;
        this.clock = clock;
        this.requiresNewTx = new TransactionTemplate(txManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** 15 分間隔の定期実行。勤務の終了時刻を過ぎたシフト ToDo を完了にする。 */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.SKIP_WHEN_DISABLED,
            gateKeys = "FEATURE_SHIFT_ENABLED",
            reason = "止まるのはシフト ToDo の自動完了だけで、シフト機能を閉じている間は触れない。再開後の同一バッチが勤務終了済みという同じ条件（日付の下限なし）で取りこぼしなく拾い直す。止まっている間もシフト ToDo には期限超過通知を出さない")
    @BatchEndpoint(name = "shift-slot-todo-completion",
            description = "勤務終了時刻を過ぎたシフト連動の個人ToDoを条件付き UPDATE で完了にする（既存データの補正は Flyway V279 の一回きり）")
    @Scheduled(fixedDelay = 900_000, initialDelay = 120_000)
    @SchedulerLock(name = "shift_slot_todo_completion", lockAtMostFor = "PT30M", lockAtLeastFor = "PT1M")
    public void run() {
        completeEndedShiftTodos(BATCH_LIMIT);
    }

    /**
     * 勤務の終了時刻を過ぎた OPEN / IN_PROGRESS のシフト ToDo を COMPLETED にする（冪等）。
     *
     * @param limit 1 回に扱う件数の上限（残りは次回が拾う）
     * @return COMPLETED にした件数
     */
    public int completeEndedShiftTodos(int limit) {
        LocalDateTime now = nowJst();
        int completed = 0;
        long afterId = 0;
        while (completed < limit) {
            List<Object[]> rows = todoRepository.findShiftSlotTodoCompletionCandidates(
                    afterId, now.toLocalDate(), PAGE_SIZE);
            if (rows.isEmpty()) {
                break;
            }
            for (Object[] r : rows) {
                long todoId = ((Number) r[0]).longValue();
                afterId = todoId;
                if (completed >= limit) {
                    break;
                }
                if (hasEnded(r[1], r[2], r[3], now) && completeOne(todoId)) {
                    completed++;
                }
            }
            if (rows.size() < PAGE_SIZE) {
                break;
            }
        }
        if (completed > 0) {
            log.info("シフト ToDo 自動完了: 件数={}", completed);
        }
        return completed;
    }

    /**
     * 1 件を独立した TX で COMPLETED にする（条件付き UPDATE。いまも未完了・未削除のときだけ）。
     * 失敗は件数に数えない（ログのみ。次回再試行）。
     */
    private boolean completeOne(long todoId) {
        try {
            Integer updated = requiresNewTx.execute(
                    tx -> todoRepository.completeShiftSlotTodoIfOpen(todoId, LocalDateTime.now()));
            return updated != null && updated > 0;
        } catch (RuntimeException e) {
            log.warn("シフト ToDo 自動完了に失敗（次回再試行）: todoId={}", todoId, e);
            return false;
        }
    }

    private static boolean hasEnded(Object slotDate, Object endTime, Object endsNextDay, LocalDateTime nowJst) {
        return ShiftSlotWorkTime.hasEnded(ShiftSlotWorkTime.toLocalDate(slotDate),
                ShiftSlotWorkTime.toLocalTime(endTime), ShiftSlotWorkTime.toBoolean(endsNextDay), nowJst);
    }

    /** 現在時刻（JST の壁時計）。 */
    private LocalDateTime nowJst() {
        return LocalDateTime.now(clock.withZone(UserZoneLocalDateTimeParser.SERVER_ZONE));
    }
}
