package com.mannschaft.app.schedule.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.schedule.CommentOption;
import com.mannschaft.app.schedule.EventType;
import com.mannschaft.app.schedule.MinViewRole;
import com.mannschaft.app.schedule.ScheduleStatus;
import com.mannschaft.app.schedule.ScheduleVisibility;
import com.mannschaft.app.schedule.dto.CreateScheduleRequest;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.schedule.repository.ScheduleRepository;
import com.mannschaft.app.team.repository.TeamOrgMembershipRepository;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.context.ApplicationEventPublisher;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 戦役 Z-C 第1陣（CMP-261127-1709）: {@link ScheduleService#checkScheduleManagementAccess(Long, Long)}（Long 版）と
 * entity 版（private）は、委譲深さの制約（AuthzControllerGuardArchTest）で分岐を二重に展開している。
 * 片方だけ直して食い違う事故を防ぐため、同じ入力（チーム / 組織 / PERSONAL × ADMIN / MEMBER / 部外者 / 運営）で
 * 両版の結果が一致することを固定する。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("Z-C1: checkScheduleManagementAccess の Long 版と entity 版の同値")
class ScheduleManagementAccessEquivalenceTest {

    @Mock private ScheduleRepository scheduleRepository;
    @Mock private ScheduleCreationWriter creationWriter;
    @Mock private EventSurveyService eventSurveyService;
    @Mock private ScheduleReminderService reminderService;
    @Mock private ApplicationEventPublisher eventPublisher;
    @Mock private ScheduleEventCategoryService eventCategoryService;
    @Mock private ContentVisibilityChecker contentVisibilityChecker;
    @Mock private ScheduleQueryService queryService;
    @Mock private ScheduleRecurrenceService recurrenceService;
    @Mock private ScheduleScheduledTaskService scheduledTaskService;
    @Mock private TeamOrgMembershipRepository teamOrgMembershipRepository;
    @Mock private ScheduleTargetService scheduleTargetService;
    @Mock private AccessControlService accessControlService;
    @Spy private ObjectMapper objectMapper = new ObjectMapper();
    @InjectMocks private ScheduleService scheduleService;

    private static final Long SCHEDULE_ID = 1L;
    private static final Long SCOPE_ID = 10L;
    private static final Long ADMIN = 1L;
    private static final Long MEMBER = 2L;
    private static final Long OUTSIDER = 3L;
    private static final Long PLATFORM = 4L;
    private static final Long OWNER = 5L;

    @BeforeEach
    void setUp() {
        given(accessControlService.isSystemAdmin(PLATFORM)).willReturn(true);
        given(accessControlService.isAdminOrAbove(any(), anyLong(), anyString()))
                .willAnswer(inv -> ADMIN.equals(inv.getArgument(0)));
        given(accessControlService.resolveEffectiveRoleName(any(), anyLong(), anyString()))
                .willAnswer(inv -> ADMIN.equals(inv.getArgument(0)) ? "ADMIN" : MEMBER.equals(inv.getArgument(0)) ? "MEMBER" : null);
        given(accessControlService.hasPermission(any(), anyLong(), anyString(), anyString())).willReturn(false);
        for (Long denied : new Long[] {MEMBER, OUTSIDER, PLATFORM}) {
            willThrow(new BusinessException(CommonErrorCode.COMMON_002))
                    .given(accessControlService).checkAdminOrAbove(eq(denied), anyLong(), anyString());
        }
    }

    private static ScheduleEntity.ScheduleEntityBuilder base() {
        return ScheduleEntity.builder().title("予定")
                .startAt(LocalDateTime.of(2030, 4, 1, 10, 0)).endAt(LocalDateTime.of(2030, 4, 1, 12, 0))
                .allDay(false).eventType(EventType.PRACTICE)
                .visibility(ScheduleVisibility.MEMBERS_ONLY).minViewRole(MinViewRole.MEMBER_PLUS)
                .status(ScheduleStatus.SCHEDULED).attendanceRequired(false)
                .commentOption(CommentOption.OPTIONAL).isException(false);
    }

    private static Object outcome(ThrowingCallable call) {
        try {
            call.call();
            return "許可";
        } catch (BusinessException e) {
            return e.getErrorCode();
        } catch (Throwable t) {
            return t.getClass().getSimpleName();
        }
    }

    private void entityVersion(ScheduleEntity schedule, Long userId) throws Throwable {
        Method m = ScheduleService.class.getDeclaredMethod("checkScheduleManagementAccess", ScheduleEntity.class, Long.class);
        m.setAccessible(true);
        try {
            m.invoke(scheduleService, schedule, userId);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    @Test
    @DisplayName("チーム / 組織 / PERSONAL × ADMIN / MEMBER / 部外者 / 運営 / 所有者の全組合せで両版の結果が一致し、運営は部外者と同じ")
    void bothVersionsAgree() {
        ScheduleEntity[] schedules = {
                base().teamId(SCOPE_ID).createdBy(ADMIN).build(),
                base().organizationId(SCOPE_ID).createdBy(ADMIN).build(),
                base().userId(OWNER).createdBy(OWNER).build()};
        Long[] users = {ADMIN, MEMBER, OUTSIDER, PLATFORM, OWNER};
        for (ScheduleEntity schedule : schedules) {
            given(scheduleRepository.findById(SCHEDULE_ID)).willReturn(Optional.of(schedule));
            for (Long user : users) {
                Object longVersion = outcome(() -> scheduleService.checkScheduleManagementAccess(SCHEDULE_ID, user));
                Object entityVersion = outcome(() -> entityVersion(schedule, user));
                assertThat(longVersion).as("scope=%s user=%s", schedule.isTeamScope() ? "TEAM" : schedule.isOrganizationScope() ? "ORG" : "PERSONAL", user)
                        .isEqualTo(entityVersion);
            }
            assertThat(outcome(() -> scheduleService.checkScheduleManagementAccess(SCHEDULE_ID, PLATFORM)))
                    .as("運営は部外者と同じ").isEqualTo(outcome(() -> scheduleService.checkScheduleManagementAccess(SCHEDULE_ID, OUTSIDER)));
        }
    }
}
