package com.mannschaft.app.school.service;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.MembershipScopeQueryService;
import com.mannschaft.app.school.dto.FamilyAttendanceNoticeRequest;
import com.mannschaft.app.school.dto.FamilyAttendanceNoticeResponse;
import com.mannschaft.app.school.dto.GuardianSchoolAttendanceTimelineResponse;
import com.mannschaft.app.school.dto.GuardianSchoolAttendanceTimelineResponse.GuardianSchoolAttendancePeriod;
import com.mannschaft.app.school.dto.GuardianSchoolAttendanceTimelineResponse.GuardianSchoolAttendanceClass;
import com.mannschaft.app.school.repository.PeriodAttendanceRecordRepository;
import com.mannschaft.app.team.service.TeamQueryService;
import com.mannschaft.app.team.service.TeamQueryService.TeamListItem;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/** 保護者本人の学校出欠を、業務トランザクションを開始する前に認可する。 */
@Component
@RequiredArgsConstructor
public class GuardianSchoolAttendanceFacade {

    private final AccessControlService accessControlService;
    private final MembershipScopeQueryService memberships;
    private final TeamQueryService teams;
    private final PeriodAttendanceRecordRepository periodRecords;
    private final FamilyAttendanceNoticeService noticeService;
    private final AuditLogService auditLogService;

    /** ACTIVE なケア対象児童について、対象校・学級および当日の時限別出欠を返す。 */
    public GuardianSchoolAttendanceTimelineResponse getChildTimeline(
            Long guardianId, Long studentUserId, LocalDate date) {
        accessControlService.checkCareLink(guardianId, studentUserId);
        List<GuardianSchoolAttendanceClass> classes = eligibleSchoolClasses(memberships.findCurrentRegularTeamIds(studentUserId));
        List<Long> teamIds = classes.stream().map(GuardianSchoolAttendanceClass::teamId).toList();
        List<GuardianSchoolAttendancePeriod> periods = teamIds.isEmpty() ? List.of()
                : periodRecords.findByStudentUserIdAndAttendanceDateAndTeamIdInOrderByPeriodNumberAscTeamIdAsc(
                        studentUserId, date, teamIds).stream()
                .map(row -> new GuardianSchoolAttendancePeriod(row.getTeamId(), row.getPeriodNumber(), row.getStatus(),
                        row.getSubjectName(), row.getLateMinutes()))
                .toList();

        auditLogService.recordSync("SCHOOL_ATTENDANCE_CHILD_TIMELINE_VIEWED", guardianId, studentUserId,
                null, null, null, null, null, null);
        return new GuardianSchoolAttendanceTimelineResponse(studentUserId, date, classes, periods);
    }

    /** ACTIVE なケア対象児童の現役在籍先に限り、従来と同じ形式で家庭連絡を保存する。 */
    public FamilyAttendanceNoticeResponse submitNotice(Long guardianId, FamilyAttendanceNoticeRequest request) {
        accessControlService.checkCareLink(guardianId, request.getStudentUserId());
        List<Long> teamIds = memberships.findCurrentRegularTeamIds(request.getStudentUserId());
        Long targetTeamId = request.getTeamId();
        if (!teamIds.contains(targetTeamId) || eligibleSchoolClasses(teamIds).stream()
                .noneMatch(schoolClass -> schoolClass.teamId().equals(targetTeamId))) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        return noticeService.saveAuthorizedNotice(guardianId, request);
    }

    private List<GuardianSchoolAttendanceClass> eligibleSchoolClasses(List<Long> currentTeamIds) {
        if (currentTeamIds.isEmpty()) {
            return List.of();
        }
        Set<Long> activeTeamIds = teams.findActiveIds(currentTeamIds);
        return teams.findListItemsByIds(activeTeamIds).values().stream()
                .filter(item -> "CLASS".equals(item.template()) || "SCHOOL".equals(item.template()))
                .sorted(Comparator.comparing(TeamListItem::id))
                .map(item -> new GuardianSchoolAttendanceClass(item.id(), item.name()))
                .toList();
    }
}
