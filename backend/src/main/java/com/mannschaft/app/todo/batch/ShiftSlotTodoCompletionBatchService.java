package com.mannschaft.app.todo.batch;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.todo.TodoStatus;
import com.mannschaft.app.todo.entity.TodoAssigneeEntity;
import com.mannschaft.app.todo.entity.TodoEntity;
import com.mannschaft.app.todo.repository.TodoAssigneeRepository;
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
import java.util.Optional;

/**
 * シフト枠連動の個人 ToDo の後始末バッチ（CMP-261202-1548）。
 *
 * <ul>
 *   <li>勤務の終了時刻（{@code ends_next_day} なら翌日。JST）を過ぎた OPEN / IN_PROGRESS のシフト ToDo を
 *       COMPLETED にする（マスター裁定 R1。15 分間隔）。{@code completed_at} は実行時刻、{@code completed_by} は
 *       NULL（システムによる完了）。{@link TodoEntity#complete} を使い、イベント・通知・監査ログは発行しない
 *       （自動完了が通知を発火しない）。取消済み・論理削除済み・本人が完了済みのものは変えない</li>
 *   <li>担当者行（{@code todo_assignees}）の無い既存のシフト ToDo を補正する。終了済みを先に完了にし、そのあと
 *       本人の担当者行（{@code assigned_by} は ToDo の {@code created_by}）を補う。Flyway は使わず、本番に既にある
 *       データもデプロイ後最初の実行で片付く</li>
 * </ul>
 *
 * <p>終了判定は {@link ShiftSlotWorkTime#hasEnded}（Hibernate 経由の {@code LocalTime}）に揃え、生 SQL で時刻を
 * 比べない（{@code hibernate.jdbc.time_zone=UTC} のため生の列値は 9 時間ずれる）。SQL は勤務日の粗い絞り込みと
 * 状態・論理削除の条件だけ。1 件ごとに独立した TX（{@code REQUIRES_NEW}）で処理し、1 件の失敗で他を止めない。</p>
 *
 * <p><b>ドメイン越境について</b>: 枠の勤務時刻は shift の表にあるため、{@link TodoRepository} の native SQL が
 * shift_slots を読み取りだけで JOIN する（書き込みは自ドメインの ToDo・担当者行のみ）。</p>
 */
@Slf4j
@Service
public class ShiftSlotTodoCompletionBatchService {

    /** 1 回の実行で扱う件数の上限（完了・補正それぞれ。残りは次回が拾う）。 */
    static final int BATCH_LIMIT = 500;

    /** 候補の取得 1 ページの件数（ID の昇順に走査する）。 */
    private static final int PAGE_SIZE = 500;

    private final TodoRepository todoRepository;
    private final TodoAssigneeRepository todoAssigneeRepository;
    private final Clock clock;
    private final TransactionTemplate requiresNewTx;

    public ShiftSlotTodoCompletionBatchService(TodoRepository todoRepository,
                                               TodoAssigneeRepository todoAssigneeRepository,
                                               PlatformTransactionManager txManager,
                                               Clock clock) {
        this.todoRepository = todoRepository;
        this.todoAssigneeRepository = todoAssigneeRepository;
        this.clock = clock;
        this.requiresNewTx = new TransactionTemplate(txManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * 補正の結果件数。
     *
     * @param completed      終了済みのため COMPLETED にした ToDo の数
     * @param assigneesAdded 補った担当者行の数
     */
    public record RepairResult(int completed, int assigneesAdded) {
    }

    /**
     * 15 分間隔の定期実行。先に終了済みを完了にし、次に担当者行の無い既存分を補正する
     * （補正は完了が先なので、補正直後に期限超過通知が一斉に出ない）。2 つは独立で、片方が失敗しても他方は走らせる。
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.SKIP_WHEN_DISABLED,
            gateKeys = "FEATURE_SHIFT_ENABLED",
            reason = "止まるのはシフト ToDo の自動完了と担当者行の補正だけで、シフト機能を閉じている間は触れない。再開後の同一バッチが勤務終了済み・担当者行なしという同じ条件で取りこぼしなく拾い直す")
    @BatchEndpoint(name = "shift-slot-todo-completion",
            description = "勤務終了時刻を過ぎたシフト連動の個人ToDoを完了にし、担当者行の無い既存のシフトToDoへ本人の担当者行を補う")
    @Scheduled(fixedDelay = 900_000, initialDelay = 120_000)
    @SchedulerLock(name = "shift_slot_todo_completion", lockAtMostFor = "PT30M", lockAtLeastFor = "PT1M")
    public void run() {
        RuntimeException failure = null;
        try {
            completeEndedShiftTodos(BATCH_LIMIT);
        } catch (RuntimeException e) {
            failure = e;
            log.error("シフト ToDo 自動完了が失敗（次回実行で再試行）", e);
        }
        try {
            repairShiftTodosWithoutAssignee(BATCH_LIMIT);
        } catch (RuntimeException e) {
            if (failure == null) {
                failure = e;
            }
            log.error("シフト ToDo の担当者行補正が失敗（次回実行で再試行）", e);
        }
        if (failure != null) {
            throw failure;
        }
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
     * 担当者行の無いシフト ToDo を補正する（冪等）。終了済みの OPEN / IN_PROGRESS を先に COMPLETED にし、
     * そのあと本人の担当者行を補う（補正直後の期限通知の一斉発火を防ぐ）。完了と担当者行の追加は別々の TX で、
     * 担当者行が補えなくても完了は残る。
     *
     * @param limit 1 回に扱う件数の上限（残りは次回が拾う）
     * @return 完了にした件数・補った担当者行の数
     */
    public RepairResult repairShiftTodosWithoutAssignee(int limit) {
        LocalDateTime now = nowJst();
        int completed = 0;
        int added = 0;
        int handled = 0;
        long afterId = 0;
        while (handled < limit) {
            List<Object[]> rows = todoRepository.findShiftSlotTodosWithoutAssignee(afterId, PAGE_SIZE);
            if (rows.isEmpty()) {
                break;
            }
            for (Object[] r : rows) {
                long todoId = ((Number) r[0]).longValue();
                afterId = todoId;
                if (handled >= limit) {
                    break;
                }
                handled++;
                long userId = ((Number) r[1]).longValue();
                Long createdBy = r[2] == null ? null : ((Number) r[2]).longValue();
                String status = String.valueOf(r[3]);
                boolean open = TodoStatus.OPEN.name().equals(status) || TodoStatus.IN_PROGRESS.name().equals(status);
                if (open && hasEnded(r[4], r[5], r[6], now) && completeOne(todoId)) {
                    completed++;
                }
                if (addAssignee(todoId, userId, createdBy)) {
                    added++;
                }
            }
            if (rows.size() < PAGE_SIZE) {
                break;
            }
        }
        if (completed > 0 || added > 0) {
            log.warn("シフト ToDo 補正: 完了={}, 担当者行を補った={}", completed, added);
        }
        return new RepairResult(completed, added);
    }

    /** 1 件を独立した TX で COMPLETED にする。いまも未完了・未削除のときだけ。失敗は件数に数えない（ログのみ）。 */
    private boolean completeOne(long todoId) {
        try {
            Boolean done = requiresNewTx.execute(tx -> {
                Optional<TodoEntity> found = todoRepository.findByIdAndDeletedAtIsNull(todoId);
                if (found.isEmpty()) {
                    return false;
                }
                TodoEntity todo = found.get();
                if (todo.getStatus() != TodoStatus.OPEN && todo.getStatus() != TodoStatus.IN_PROGRESS) {
                    return false;
                }
                todo.complete(null);
                todoRepository.save(todo);
                return true;
            });
            return Boolean.TRUE.equals(done);
        } catch (RuntimeException e) {
            log.warn("シフト ToDo 自動完了に失敗（次回再試行）: todoId={}", todoId, e);
            return false;
        }
    }

    /** 1 件を独立した TX で担当者行を補う。既にあれば何もしない。失敗は他へ波及させない。 */
    private boolean addAssignee(long todoId, long userId, Long assignedBy) {
        try {
            Boolean added = requiresNewTx.execute(tx -> {
                if (todoAssigneeRepository.existsByTodoIdAndUserId(todoId, userId)) {
                    return false;
                }
                todoAssigneeRepository.saveAndFlush(TodoAssigneeEntity.builder()
                        .todoId(todoId).userId(userId).assignedBy(assignedBy).build());
                return true;
            });
            return Boolean.TRUE.equals(added);
        } catch (RuntimeException e) {
            log.warn("シフト ToDo の担当者行の補正に失敗（次回再試行）: todoId={}, userId={}", todoId, userId, e);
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
