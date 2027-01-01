package com.mannschaft.app.schedule.service;

import com.mannschaft.app.schedule.EventType;
import com.mannschaft.app.schedule.MinViewRole;
import com.mannschaft.app.schedule.ScheduleStatus;
import com.mannschaft.app.schedule.ScheduleTargetMode;
import com.mannschaft.app.schedule.ScheduleVisibility;
import com.mannschaft.app.schedule.dto.SchedulePublicPeriod;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.schedule.repository.ScheduleRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyIterable;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** {@link SchedulePublicPeriodService} の単体テスト（F19.1 公開イベントの日時）。 */
@ExtendWith(MockitoExtension.class)
@DisplayName("SchedulePublicPeriodService 単体テスト")
class SchedulePublicPeriodServiceTest {

    private static final Long SCOPE_ID = 10L;
    private static final LocalDateTime START = LocalDateTime.of(2027, 2, 3, 10, 0);
    private static final LocalDateTime END = LocalDateTime.of(2027, 2, 3, 12, 30);
    private static final OffsetDateTime START_JST = OffsetDateTime.parse("2027-02-03T10:00:00+09:00");
    private static final OffsetDateTime END_JST = OffsetDateTime.parse("2027-02-03T12:30:00+09:00");

    @Mock
    private ScheduleRepository scheduleRepository;

    @InjectMocks
    private SchedulePublicPeriodService service;

    @ParameterizedTest(name = "最低閲覧ロール {0}")
    @EnumSource(value = MinViewRole.class, names = "ADMIN_ONLY", mode = EnumSource.Mode.EXCLUDE)
    @DisplayName("スコープの全員に見える予定は、チーム・組織のどちらでも日時を返す")
    void shareableSchedule_returnsPeriod(MinViewRole role) {
        given(scheduleRepository.findAllById(anyIterable()))
                .willReturn(List.of(withId(1L, team(SCOPE_ID).minViewRole(role).build())))
                .willReturn(List.of(withId(2L, organization(SCOPE_ID).minViewRole(role).build())));

        assertThat(service.findTeamPeriods(SCOPE_ID, List.of(1L)))
                .isEqualTo(Map.of(1L, new SchedulePublicPeriod(START_JST, END_JST, false)));
        assertThat(service.findOrganizationPeriods(SCOPE_ID, List.of(2L)))
                .isEqualTo(Map.of(2L, new SchedulePublicPeriod(START_JST, END_JST, false)));
    }

    @Test
    @DisplayName("完了した予定・終日・終了日時なしも日時を返す")
    void completedAllDayWithoutEnd_returnsPeriod() {
        given(scheduleRepository.findAllById(anyIterable())).willReturn(List.of(withId(1L,
                team(SCOPE_ID).status(ScheduleStatus.COMPLETED).allDay(true).endAt(null).build())));

        assertThat(service.findTeamPeriods(SCOPE_ID, List.of(1L)))
                .isEqualTo(Map.of(1L, new SchedulePublicPeriod(START_JST, null, true)));
    }

    @Test
    @DisplayName("同じ番号でもチームと組織は別のスコープとして扱い、他スコープ・個人の予定は返さない")
    void otherScope_isExcluded() {
        given(scheduleRepository.findAllById(anyIterable())).willReturn(List.of(
                withId(1L, team(SCOPE_ID).build()),
                withId(2L, organization(SCOPE_ID).build()),
                withId(3L, team(SCOPE_ID + 1).build()),
                withId(4L, organization(SCOPE_ID + 1).build()),
                withId(5L, base().userId(SCOPE_ID).build())));
        List<Long> ids = List.of(1L, 2L, 3L, 4L, 5L);

        assertThat(service.findTeamPeriods(SCOPE_ID, ids)).containsOnlyKeys(1L);
        assertThat(service.findOrganizationPeriods(SCOPE_ID, ids)).containsOnlyKeys(2L);
    }

    @Test
    @DisplayName("管理者のみ・カスタム公開範囲・対象者限定・中止の予定は返さない")
    void restrictedOrCancelled_isExcluded() {
        given(scheduleRepository.findAllById(anyIterable())).willReturn(List.of(
                withId(1L, team(SCOPE_ID).minViewRole(MinViewRole.ADMIN_ONLY).build()),
                withId(2L, team(SCOPE_ID).visibility(ScheduleVisibility.CUSTOM_TEMPLATE).build()),
                withId(3L, team(SCOPE_ID).targetMode(ScheduleTargetMode.SELECTED_MEMBERS).build()),
                withId(4L, team(SCOPE_ID).status(ScheduleStatus.CANCELLED).build())));

        assertThat(service.findTeamPeriods(SCOPE_ID, List.of(1L, 2L, 3L, 4L))).isEmpty();
    }

    @Test
    @DisplayName("複数件でも取得は1回。null と重複は除く")
    void multipleIds_areFetchedOnce() {
        given(scheduleRepository.findAllById(anyIterable())).willReturn(List.of(
                withId(1L, team(SCOPE_ID).build()), withId(2L, team(SCOPE_ID).build())));

        assertThat(service.findTeamPeriods(SCOPE_ID, Arrays.asList(1L, null, 2L, 1L))).containsOnlyKeys(1L, 2L);

        verify(scheduleRepository, times(1)).findAllById(java.util.Set.of(1L, 2L));
    }

    @Test
    @DisplayName("ID が無ければ DB に行かない")
    void emptyIds_doNotTouchDatabase() {
        assertThat(service.findTeamPeriods(SCOPE_ID, List.of())).isEmpty();
        assertThat(service.findOrganizationPeriods(SCOPE_ID, Arrays.asList((Long) null))).isEmpty();

        verifyNoInteractions(scheduleRepository);
    }

    private static ScheduleEntity.ScheduleEntityBuilder<?, ?> team(Long teamId) {
        return base().teamId(teamId);
    }

    private static ScheduleEntity.ScheduleEntityBuilder<?, ?> organization(Long organizationId) {
        return base().organizationId(organizationId).visibility(ScheduleVisibility.ORGANIZATION);
    }

    private static ScheduleEntity.ScheduleEntityBuilder<?, ?> base() {
        return ScheduleEntity.builder().title("予定の題名").startAt(START).endAt(END)
                .eventType(EventType.EVENT).visibility(ScheduleVisibility.MEMBERS_ONLY)
                .minViewRole(MinViewRole.MEMBER_PLUS).status(ScheduleStatus.SCHEDULED);
    }

    private static ScheduleEntity withId(Long id, ScheduleEntity schedule) {
        ReflectionTestUtils.setField(schedule, "id", id);
        return schedule;
    }
}
