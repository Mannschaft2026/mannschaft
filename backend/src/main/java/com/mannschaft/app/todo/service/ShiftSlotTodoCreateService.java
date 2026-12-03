package com.mannschaft.app.todo.service;

import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

/**
 * シフト枠の担当者に、枠連動の個人 TODO を作る ToDo ドメインの Service（CMP-261202-1521）。
 *
 * <p><b>試練（red テスト先行）のための骨組み</b>。本体は出陣で実装する。TX はこの Service に閉じ、
 * シフト側（{@code ShiftToTaskService}）は値を組み立てて呼ぶだけにする。
 * 期待する振る舞いは {@code ShiftPublishTodoCreationContractIT} が定める。</p>
 */
@Service
public class ShiftSlotTodoCreateService {

    /**
     * 作成対象の 1 組（枠 × 担当者）。値だけを運ぶ（シフトの Entity を渡さない）。
     *
     * @param slotId    シフト枠ID（{@code linked_shift_slot_id}）
     * @param userId    担当者のユーザーID（個人 TODO の {@code scope_id}）
     * @param slotDate  勤務日（期限日）
     * @param startTime 勤務開始時刻（期限時刻）
     * @param endTime   勤務終了時刻
     */
    public record SlotAssignee(Long slotId, Long userId, LocalDate slotDate, LocalTime startTime, LocalTime endTime) {
    }

    /**
     * 作成結果の件数。
     *
     * @param created 新規に作った組の数
     * @param skipped すでに ToDo が在る（取消済み含む）ため作らなかった組の数
     * @param failed  作成に失敗した組の数（他の組は止めない）
     */
    public record CreateResult(int created, int skipped, int failed) {
    }

    /**
     * 渡された組のうち、枠連動の個人 TODO がまだ無い組だけを作る（冪等）。
     * {@code linked_schedule_id} は NULL、{@code linked_shift_slot_id} は枠、scope は PERSONAL / 本人。
     * 1 組の失敗で他の組を止めず、失敗は件数で返す。
     *
     * @param assignees 枠 × 担当者
     * @param createdBy 作成者（公開操作者）
     * @return 作成・スキップ・失敗の件数
     */
    public CreateResult createMissingPersonalTodos(List<SlotAssignee> assignees, Long createdBy) {
        throw new UnsupportedOperationException("CMP-261202-1521: 出陣で実装する");
    }
}
