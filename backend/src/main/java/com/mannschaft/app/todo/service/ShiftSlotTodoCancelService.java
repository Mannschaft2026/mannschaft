package com.mannschaft.app.todo.service;

import com.mannschaft.app.todo.TodoStatus;
import com.mannschaft.app.todo.entity.TodoEntity;
import com.mannschaft.app.todo.repository.TodoRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;

/**
 * シフト枠から割当を外された人の、枠連動の個人 TODO を取り消す ToDo ドメインの Service（CMP-261125-2115・R4）。
 *
 * <p>シフト公開時に自動作成された個人 TODO（{@code linked_shift_slot_id} が枠、{@code scope_type=PERSONAL}、
 * {@code scope_id} が本人）のうち、未完了（OPEN / IN_PROGRESS）のものだけを CANCELLED にする。
 * 完了済み・取消済み・論理削除済みには触れない。ステータス遷移は {@link TodoEntity#changeStatus} に任せ、
 * SQL で直接書き換えない。</p>
 *
 * <p>呼び出し元はシフトドメインの割当解除の後始末（{@code ShiftAssignmentRemovalAftermathService}）。
 * ToDo はシフトとは別ドメインなので、シフト側は ToDo の Repository を直接参照せず本 Service を呼ぶ
 * （前例 {@code ShiftArchivedTodoCancelService} は Repository を直接参照していた）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional
public class ShiftSlotTodoCancelService {

    private final TodoRepository todoRepository;

    /**
     * 指定の枠に紐づく、指定ユーザーの未完了の個人 TODO を CANCELLED にする。
     *
     * @param slotId  シフト枠ID
     * @param userIds 割当を外されたユーザーID
     * @return 取り消した件数
     */
    public int cancelPersonalTodosForUnassignedUsers(Long slotId, Collection<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return 0;
        }
        List<TodoEntity> targets = todoRepository.findOpenPersonalShiftSlotTodos(slotId, userIds);
        if (targets.isEmpty()) {
            return 0;
        }
        targets.forEach(todo -> todo.changeStatus(TodoStatus.CANCELLED, null));
        todoRepository.saveAll(targets);
        log.info("割当解除に伴う個人 TODO の自動取消: slotId={}, 件数={}", slotId, targets.size());
        return targets.size();
    }
}
