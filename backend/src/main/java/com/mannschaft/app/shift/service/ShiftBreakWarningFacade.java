package com.mannschaft.app.shift.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.shift.ShiftErrorCode;
import com.mannschaft.app.shift.dto.ShiftBreakWarningResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 休憩不足の警告の <b>認可ファサード</b>（トランザクションの外。CMP-260909-2155）。
 *
 * <p>警告はシフト作成者のための注意であり、メンバー全員の割当を突き合わせた結果を返すので、
 * 割当を伏せずに読める「管理者の形の閲覧」（{@link ShiftManageAccessGate#canView}）に限る。
 * 拒否の作り分けは充足サマリー（{@code ShiftScheduleFacade#getScheduleSummary}）と同じにする:</p>
 * <pre>
 * 部外者（越境）・対象不在           404 SHIFT_001
 * 同チーム一般メンバー（公開済み）   403 COMMON_002
 * 同チーム一般メンバー（未公開）     404 SHIFT_001（未公開のシフト表の実在を所属者にも示さない）
 * 同チーム SUPPORTER                 403 COMMON_002（公開状態に依らない）
 * ADMIN／MANAGE_SHIFTS 付き DEPUTY_ADMIN／閲覧切替 ON の DEPUTY_ADMIN   200
 * </pre>
 */
@Service
@RequiredArgsConstructor
public class ShiftBreakWarningFacade {

    private static final String TEAM = "TEAM";

    private final ShiftSlotService slotService;
    private final ShiftBreakWarningService breakWarningService;
    private final ShiftManageAccessGate manageGate;
    private final AccessControlService accessControlService;

    /**
     * シフト表の休憩不足の警告を取得する。
     *
     * @param scheduleId シフト表 ID
     * @param userId     操作者
     * @return 休憩不足の警告（勤務日昇順 → メンバー ID 昇順）
     */
    public List<ShiftBreakWarningResponse> listBreakWarnings(Long scheduleId, Long userId) {
        ShiftScheduleScope scope = slotService.resolveScheduleScope(scheduleId);
        if (scope.isHidden() && !manageGate.canView(userId, scope.teamId())) {
            // 越境は不在と同じ 404、在籍の無い user_roles のみの管理者は所属者向けの 403。
            manageGate.requireMemberOrConceal(userId, scope.teamId(), ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
            if (!accessControlService.isSupporter(userId, scope.teamId(), TEAM)) {
                throw new BusinessException(ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
            }
        }
        manageGate.requireViewOrConceal(userId, scope.teamId(), ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
        return breakWarningService.listBreakWarnings(scheduleId);
    }
}
