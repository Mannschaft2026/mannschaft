package com.mannschaft.app.todo.service;

import com.mannschaft.app.todo.TodoCancelReason;
import com.mannschaft.app.todo.entity.TodoEntity;
import com.mannschaft.app.todo.repository.TodoRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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
}
