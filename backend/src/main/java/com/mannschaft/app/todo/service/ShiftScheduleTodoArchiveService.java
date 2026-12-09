package com.mannschaft.app.todo.service;

import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.todo.TodoCancelReason;
import com.mannschaft.app.todo.entity.TodoEntity;
import com.mannschaft.app.todo.repository.TodoRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * シフト表のアーカイブ（ARCHIVED 遷移）に伴い、そのシフト表のシフト ToDo を取り消す ToDo ドメインの Service。
 * F03.5 Phase 4-γ / CMP-261203-1211（CMP-261203-0909 を取り込み、shift ドメインの旧
 * {@code ShiftArchivedTodoCancelService} から移設）。
 *
 * <p>対象は、シフト表の枠に紐づく（{@code linked_shift_slot_id}）未完了（OPEN / IN_PROGRESS）・未削除の ToDo。
 * 完了済み・取消済み・論理削除済みには触れない。取消は {@link TodoEntity#cancelBySystem} で理由
 * {@link TodoCancelReason#SHIFT_ARCHIVED} を記録する（アーカイブ解除で、アーカイブが取り消した ToDo だけを戻すため）。</p>
 *
 * <p>シフト表が<b>いまも ARCHIVED のときだけ</b>取り消す（{@link TodoRepository#lockOpenShiftLinkedTodosOfArchivedSchedule}）。
 * 呼び出し元はシフトドメインの非同期リスナー（{@code ShiftArchivedToTodoCancelListener}・AFTER_COMMIT）なので、アーカイブの
 * 直後にアーカイブ解除がコミットされた場合に、解除の後で取り消してしまう競合を防ぐ。ToDo はシフトとは別ドメインなので、
 * シフト側は ToDo の Repository・Entity を参照せず本 Service を呼ぶ（番人 {@code ShiftTodoCreationBoundaryArchTest}）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional
public class ShiftScheduleTodoArchiveService {

    private final TodoRepository todoRepository;
    private final Clock clock;

    /**
     * 指定シフト表がいまも ARCHIVED なら、紐づく未完了のシフト ToDo を CANCELLED（理由 SHIFT_ARCHIVED）にする。
     *
     * @param scheduleId アーカイブされたシフトスケジュールID
     * @return 取り消した件数（シフト表が ARCHIVED でなければ 0）
     */
    public int cancelForArchivedSchedule(Long scheduleId) {
        List<TodoEntity> targets = todoRepository.lockOpenShiftLinkedTodosOfArchivedSchedule(scheduleId);
        if (targets.isEmpty()) {
            log.info("シフトARCHIVED時Todoキャンセル対象なし（ARCHIVEDでない場合を含む）: scheduleId={}", scheduleId);
            return 0;
        }
        targets.forEach(todo -> todo.cancelBySystem(TodoCancelReason.SHIFT_ARCHIVED));
        todoRepository.saveAll(targets);
        log.info("シフトARCHIVED時Todo自動キャンセル: scheduleId={}, 件数={}", scheduleId, targets.size());
        return targets.size();
    }

    /**
     * シフト表のアーカイブ解除に伴い、アーカイブが取り消した ToDo を OPEN に戻す（CMP-261203-1211 PR-2）。
     *
     * <p>戻すのは次をすべて満たす ToDo だけ（述語は {@link TodoRepository#REOPENABLE_TODO_FROM_WHERE}。影響件数の照会と共通）:</p>
     * <ul>
     *   <li>理由 {@code SHIFT_ARCHIVED} の CANCELLED・未削除（本人の取消・割当解除の取消は戻さない）</li>
     *   <li>いまも枠の割当 JSON に本人がいる</li>
     *   <li>枠がまだ終わっていない（{@link ShiftSlotWorkTime#hasEnded}。JST の壁時計）</li>
     * </ul>
     * <p>シフト表が<b>いまも PUBLISHED のときだけ</b>行う（解除の直後に再アーカイブされた場合、アーカイブの後で再開しない。
     * {@link #cancelForArchivedSchedule} と対称のロック付きの読み取り）。再開した ToDo は OPEN・理由 NULL。</p>
     *
     * @param scheduleId アーカイブ解除されたシフトスケジュールID
     * @return 再開した件数（シフト表が PUBLISHED でなければ 0）
     */
    public int reopenForUnarchivedSchedule(Long scheduleId) {
        List<Object[]> rows = todoRepository.lockReopenableTodosOfPublishedSchedule(scheduleId);
        List<Long> ids = endedFilteredTodoIds(rows);
        if (ids.isEmpty()) {
            log.info("アーカイブ解除時Todo再開対象なし（PUBLISHEDでない場合を含む）: scheduleId={}", scheduleId);
            return 0;
        }
        List<TodoEntity> targets = todoRepository.findAllById(ids);
        targets.forEach(TodoEntity::reopenAfterShiftUnarchived);
        todoRepository.saveAll(targets);
        log.info("アーカイブ解除時Todo再開: scheduleId={}, 件数={}", scheduleId, targets.size());
        return targets.size();
    }

    /**
     * アーカイブ解除で OPEN に戻る ToDo の件数を数える（影響件数の照会用・読み取りだけ。ロックなし）。
     * 実行時（{@link #reopenForUnarchivedSchedule}）と同じ述語・同じ終了判定で数える。
     */
    @Transactional(readOnly = true)
    public int countReopenableForSchedule(Long scheduleId) {
        return endedFilteredTodoIds(todoRepository.findReopenableTodoRowsOfSchedule(scheduleId)).size();
    }

    /**
     * アーカイブで取り消される ToDo の件数を数える（影響件数の照会用・読み取りだけ）。
     * 実行時（{@link #cancelForArchivedSchedule}）と同じ述語から、シフト表の状態条件だけを除いて数える。
     */
    @Transactional(readOnly = true)
    public int countCancellableForSchedule(Long scheduleId) {
        return todoRepository.countOpenShiftLinkedTodosOfSchedule(scheduleId);
    }

    /**
     * 整合バッチ用（取りこぼしの受け皿）: いまも PUBLISHED なのに、再開候補の ToDo が残っているシフト表の ID を返す。
     * アーカイブ解除の非同期リスナーが失敗した・イベントが捨てられた場合に、状態だけを見て拾い直すため。
     * 1 件ずつ {@link #reopenForUnarchivedSchedule} を呼ぶ（呼び出し側が別 TX で呼ぶ）。
     *
     * @param limit 1 回の上限（残りは次回が拾う。冪等）
     */
    @Transactional(readOnly = true)
    public List<Long> findPublishedSchedulesWithReopenableTodos(int limit) {
        LocalDate fromDate = nowJst().toLocalDate().minusDays(1);
        return todoRepository.findPublishedScheduleIdsWithReopenableTodos(null, fromDate, limit);
    }

    /** 候補の行（todo_id, slot_date, end_time, ends_next_day）から、勤務がまだ終わっていないものの ToDo ID を返す。 */
    private List<Long> endedFilteredTodoIds(List<Object[]> rows) {
        LocalDateTime now = nowJst();
        List<Long> ids = new ArrayList<>();
        for (Object[] r : rows) {
            boolean ended = ShiftSlotWorkTime.hasEnded(ShiftSlotWorkTime.toLocalDate(r[1]),
                    ShiftSlotWorkTime.toLocalTime(r[2]), ShiftSlotWorkTime.toBoolean(r[3]), now);
            if (!ended) {
                ids.add(((Number) r[0]).longValue());
            }
        }
        return ids;
    }

    /** 現在時刻（JST の壁時計。{@link ShiftSlotTodoCreateService} と同じ）。 */
    private LocalDateTime nowJst() {
        return LocalDateTime.now(clock.withZone(UserZoneLocalDateTimeParser.SERVER_ZONE));
    }
}
