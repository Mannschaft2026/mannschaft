package com.mannschaft.app.shift.service;

import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.role.service.RoleService;
import com.mannschaft.app.shift.ShiftErrorCode;
import com.mannschaft.app.shift.dto.ShiftAuthoringCandidatesResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** 候補表示の管理認可と他ドメインの一括取得を、シフト読取TXの外で行う。 */
@Service
@RequiredArgsConstructor
public class ShiftAuthoringCandidatesFacade {
    private final ShiftSlotService slotService;
    private final ShiftManageAccessGate manageGate;
    private final RoleService roleService;
    private final NameResolverService nameResolverService;
    private final ShiftAuthoringCandidatesService candidatesService;

    /** 閲覧専用の副管理者には公開状態に依らず候補を開示しない。 */
    public ShiftAuthoringCandidatesResponse getAuthoringCandidates(Long scheduleId, LocalDate date, Long userId) {
        ShiftScheduleScope scope = slotService.resolveScheduleScope(scheduleId);
        ShiftManageAccessGate.ViewAccess prior = manageGate.concealHiddenFromNonViewer(
                userId, scope, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
        manageGate.requireManageOrConceal(userId, scope.teamId(), ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND, prior);
        List<Long> candidates = roleService.getMemberCandidateUserIdsByTeamId(scope.teamId()).stream().distinct().toList();
        Map<Long, String> names = nameResolverService.resolveUserDisplayNames(candidates);
        return candidatesService.getAuthoringCandidates(scheduleId, date, candidates, names);
    }
}
