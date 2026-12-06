package com.mannschaft.app.school.service;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.MembershipScopeQueryService;
import com.mannschaft.app.schedule.AttendanceStatus;
import com.mannschaft.app.school.dto.FamilyAttendanceNoticeRequest;
import com.mannschaft.app.school.dto.FamilyAttendanceNoticeResponse;
import com.mannschaft.app.school.dto.GuardianSchoolAttendanceTimelineResponse;
import com.mannschaft.app.school.entity.FamilyNoticeType;
import com.mannschaft.app.school.entity.PeriodAttendanceRecordEntity;
import com.mannschaft.app.school.repository.PeriodAttendanceRecordRepository;
import com.mannschaft.app.team.service.TeamQueryService;
import com.mannschaft.app.team.service.TeamQueryService.TeamListItem;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class GuardianSchoolAttendanceFacadeTest {

    private static final long GUARDIAN_ID = 10L;
    private static final long STUDENT_ID = 20L;
    private static final long CLASS_ID = 30L;
    private static final long SCHOOL_ID = 40L;
    private static final long CLUB_ID = 50L;
    private static final long INACTIVE_ID = 60L;
    private static final long NON_MEMBER_ID = 70L;
    private static final LocalDate DATE = LocalDate.of(2026, 5, 12);

    @Mock
    private AccessControlService accessControlService;
    @Mock
    private MembershipScopeQueryService memberships;
    @Mock
    private TeamQueryService teams;
    @Mock
    private PeriodAttendanceRecordRepository periodRecords;
    @Mock
    private FamilyAttendanceNoticeService noticeService;
    @Mock
    private AuditLogService auditLogService;

    @InjectMocks
    private GuardianSchoolAttendanceFacade facade;

    @Test
    @DisplayName("タイムラインは子の現役所属のうち有効な CLASS/SCHOOL の時限だけを取得する")
    void eligibleClassPeriods() {
        givenEligibleClasses();
        given(periodRecords.findByStudentUserIdAndAttendanceDateAndTeamIdInOrderByPeriodNumberAscTeamIdAsc(
                STUDENT_ID, DATE, List.of(CLASS_ID, SCHOOL_ID)))
                .willReturn(List.of(PeriodAttendanceRecordEntity.builder()
                        .teamId(SCHOOL_ID).studentUserId(STUDENT_ID).attendanceDate(DATE)
                        .periodNumber(1).status(AttendanceStatus.PARTIAL).subjectName("国語").lateMinutes(5)
                        .comment("保護者用レスポンスに含めない").build()));

        var result = facade.getChildTimeline(GUARDIAN_ID, STUDENT_ID, DATE);

        assertThat(result.studentUserId()).isEqualTo(STUDENT_ID);
        assertThat(result.attendanceDate()).isEqualTo(DATE);
        assertThat(result.classes()).containsExactly(
                new GuardianSchoolAttendanceTimelineResponse.GuardianSchoolAttendanceClass(CLASS_ID, "学級"),
                new GuardianSchoolAttendanceTimelineResponse.GuardianSchoolAttendanceClass(SCHOOL_ID, "学校"));
        assertThat(result.periods()).containsExactly(
                new GuardianSchoolAttendanceTimelineResponse.GuardianSchoolAttendancePeriod(
                        SCHOOL_ID, 1, AttendanceStatus.PARTIAL, "国語", 5));
        verify(auditLogService).recordSync("SCHOOL_ATTENDANCE_CHILD_TIMELINE_VIEWED", GUARDIAN_ID, STUDENT_ID,
                null, null, null, null, null, null);
    }

    @Test
    @DisplayName("連携中でも現役 MEMBER の所属がなければタイムラインは空")
    void linkedChildWithoutEnrollment() {
        given(memberships.findCurrentRegularTeamIds(STUDENT_ID)).willReturn(List.of());

        var result = facade.getChildTimeline(GUARDIAN_ID, STUDENT_ID, DATE);

        assertThat(result.classes()).isEmpty();
        assertThat(result.periods()).isEmpty();
        verifyNoInteractions(teams, periodRecords);
    }

    @Test
    @DisplayName("ACTIVE ケアリンクがなければ閲覧も連絡も対象の照会・保存前に拒否")
    void missingActiveCareLink() {
        willThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .given(accessControlService).checkCareLink(GUARDIAN_ID, STUDENT_ID);

        assertThatThrownBy(() -> facade.getChildTimeline(GUARDIAN_ID, STUDENT_ID, DATE))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> facade.submitNotice(GUARDIAN_ID, notice(CLASS_ID)))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(memberships, teams, periodRecords, noticeService, auditLogService);
    }

    @ParameterizedTest
    @ValueSource(longs = {CLASS_ID, SCHOOL_ID})
    @DisplayName("有効な CLASS/SCHOOL に対する従来の連絡は認証された送信者で保存")
    void acceptsNoticeForEitherSchoolTemplate(long teamId) {
        givenEligibleClasses();
        var req = notice(teamId);
        var submitted = FamilyAttendanceNoticeResponse.builder().id(91L).build();
        given(noticeService.saveAuthorizedNotice(GUARDIAN_ID, req)).willReturn(submitted);

        assertThat(facade.submitNotice(GUARDIAN_ID, req)).isSameAs(submitted);
        verify(accessControlService).checkCareLink(GUARDIAN_ID, STUDENT_ID);
    }

    @ParameterizedTest
    @ValueSource(longs = {CLUB_ID, INACTIVE_ID, NON_MEMBER_ID})
    @DisplayName("学校対象外・無効・現役 MEMBER でない宛先の連絡は保存しない")
    void refusesNoticeForIneligibleTeam(long teamId) {
        given(memberships.findCurrentRegularTeamIds(STUDENT_ID))
                .willReturn(List.of(CLASS_ID, SCHOOL_ID, CLUB_ID, INACTIVE_ID));
        if (teamId != NON_MEMBER_ID) {
            givenActiveTeams();
        }

        assertThatThrownBy(() -> facade.submitNotice(GUARDIAN_ID, notice(teamId)))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(noticeService);
    }

    private void givenEligibleClasses() {
        given(memberships.findCurrentRegularTeamIds(STUDENT_ID))
                .willReturn(List.of(CLASS_ID, SCHOOL_ID, CLUB_ID, INACTIVE_ID));
        givenActiveTeams();
    }

    private void givenActiveTeams() {
        given(teams.findActiveIds(List.of(CLASS_ID, SCHOOL_ID, CLUB_ID, INACTIVE_ID)))
                .willReturn(Set.of(CLASS_ID, SCHOOL_ID, CLUB_ID));
        given(teams.findListItemsByIds(Set.of(CLASS_ID, SCHOOL_ID, CLUB_ID))).willReturn(Map.of(
                CLASS_ID, new TeamListItem(CLASS_ID, "class", "学級", "PRIVATE", null, "CLASS"),
                SCHOOL_ID, new TeamListItem(SCHOOL_ID, "school", "学校", "PRIVATE", null, "SCHOOL"),
                CLUB_ID, new TeamListItem(CLUB_ID, "club", "クラブ", "PRIVATE", null, "CLUB")));
    }

    private static FamilyAttendanceNoticeRequest notice(long teamId) {
        return FamilyAttendanceNoticeRequest.builder()
                .teamId(teamId).studentUserId(STUDENT_ID).attendanceDate(DATE)
                .noticeType(FamilyNoticeType.ABSENCE).build();
    }
}
