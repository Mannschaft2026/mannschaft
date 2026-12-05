package com.mannschaft.app.shift.service;

import com.mannschaft.app.shift.ShiftAssignedUserIds;
import com.mannschaft.app.shift.dto.ShiftBreakWarningResponse;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shift.service.ShiftBreakRequirementEvaluator.AssignedShift;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * シフト表の休憩不足の警告を組み立てる（CMP-260909-2155・設計 F03.5 §11.3.6）。
 *
 * <p>判定の本体は純粋関数 {@link ShiftBreakRequirementEvaluator}。本クラスは割当の正本
 * （{@code shift_slots.assigned_user_ids}）を読んで判定へ渡すだけで、何も書き込まない。
 * 突き合わせる範囲は<b>同じシフト表の枠だけ</b>（重なり判定 §11.3.5 と同じ。他のシフト表・他チームの勤務は見ない）。
 * 論理削除済みの枠は Entity の {@code @SQLRestriction} で除かれる。</p>
 *
 * <p>認可は呼び出し側の {@link ShiftSlotFacade#listBreakWarnings}（トランザクションの外）で済ませてから呼ぶこと。</p>
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ShiftBreakWarningService {

    private final ShiftSlotRepository slotRepository;

    /**
     * シフト表の休憩不足を列挙する。
     *
     * @param scheduleId シフト表 ID（存在・認可は確認済み）
     * @return 休憩不足の警告（勤務日昇順 → メンバー ID 昇順）。無ければ空
     */
    public List<ShiftBreakWarningResponse> listBreakWarnings(Long scheduleId) {
        List<AssignedShift> shifts = new ArrayList<>();
        for (ShiftSlotEntity slot : slotRepository.findByScheduleIdOrderBySlotDateAscStartTimeAsc(scheduleId)) {
            List<Long> userIds = ShiftAssignedUserIds.parse(slot.getAssignedUserIds()).stream()
                    .filter(Objects::nonNull)
                    .distinct()
                    .toList();
            for (Long userId : userIds) {
                shifts.add(new AssignedShift(slot.getId(), userId, slot.getSlotDate(), slot.getStartTime(),
                        slot.getEndTime(), slot.isEndsNextDay()));
            }
        }
        return ShiftBreakRequirementEvaluator.evaluate(shifts).stream()
                .map(s -> new ShiftBreakWarningResponse(ShiftBreakWarningResponse.BREAK_TIME_SHORTAGE,
                        s.userId(), s.workDate(), s.workMinutes(), s.breakMinutes(), s.requiredBreakMinutes(),
                        s.slotIds()))
                .toList();
    }
}
