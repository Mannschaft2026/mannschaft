package com.mannschaft.app.todo.batch;

import com.mannschaft.app.todo.repository.TodoAssigneeRepository;
import com.mannschaft.app.todo.repository.TodoRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;

/**
 * シフト枠連動の個人 ToDo の後始末バッチ（CMP-261202-1548。試練のスタブ・未実装）。
 *
 * <ul>
 *   <li>勤務の終了時刻（{@code ends_next_day} なら翌日。JST）を過ぎた OPEN / IN_PROGRESS のシフト ToDo を
 *       COMPLETED にする（マスター裁定 R1。定期実行は 15 分程度・{@code @SchedulerLock}・{@code @BatchEndpoint}）</li>
 *   <li>担当者行（{@code todo_assignees}）の無い既存のシフト ToDo を補正する（終了済みを先に完了にし、そのあと担当者行を補う）</li>
 * </ul>
 *
 * <p>終了判定は {@code ShiftSlotTodoCreateService#hasEnded}（Hibernate 経由の {@code LocalTime}）を共用し、
 * 生 SQL で時刻を比べない（{@code hibernate.jdbc.time_zone=UTC} のため生の列値は 9 時間ずれる）。</p>
 */
@Service
public class ShiftSlotTodoCompletionBatchService {

    private final TodoRepository todoRepository;
    private final TodoAssigneeRepository todoAssigneeRepository;
    private final PlatformTransactionManager txManager;
    private final Clock clock;

    public ShiftSlotTodoCompletionBatchService(TodoRepository todoRepository,
                                               TodoAssigneeRepository todoAssigneeRepository,
                                               PlatformTransactionManager txManager,
                                               Clock clock) {
        this.todoRepository = todoRepository;
        this.todoAssigneeRepository = todoAssigneeRepository;
        this.txManager = txManager;
        this.clock = clock;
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
     * 定期実行の入口（15 分程度の間隔・{@code @SchedulerLock}・{@code @BatchEndpoint} を付ける想定）。
     */
    public void run() {
        throw new UnsupportedOperationException("CMP-261202-1548 未実装");
    }

    /**
     * 勤務の終了時刻を過ぎた OPEN / IN_PROGRESS のシフト ToDo を COMPLETED にする（冪等）。
     *
     * @param limit 1 回に扱う件数の上限（残りは次回が拾う）
     * @return COMPLETED にした件数
     */
    public int completeEndedShiftTodos(int limit) {
        throw new UnsupportedOperationException("CMP-261202-1548 未実装");
    }

    /**
     * 担当者行の無いシフト ToDo を補正する（冪等）。終了済みの OPEN / IN_PROGRESS を先に COMPLETED にし、
     * そのあと本人の担当者行を補う（補正直後の期限通知の一斉発火を防ぐ）。
     *
     * @param limit 1 回に扱う件数の上限（残りは次回が拾う）
     * @return 完了にした件数・補った担当者行の数
     */
    public RepairResult repairShiftTodosWithoutAssignee(int limit) {
        throw new UnsupportedOperationException("CMP-261202-1548 未実装");
    }
}
