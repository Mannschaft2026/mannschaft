package com.mannschaft.app.shift.service;

import com.mannschaft.app.shift.ShiftScheduleStatus;
import com.mannschaft.app.shift.dto.MyConfirmedSlotResponse;
import com.mannschaft.app.shift.entity.ShiftPositionEntity;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.repository.ShiftPositionRepository;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.team.repository.TeamRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 自分の確定シフト一覧の単体テスト。
 *
 * <ul>
 *   <li>CMP-260903-0651: 未公開シフト表を遮断する（可視性 FULL 以外を返さない）。</li>
 *   <li>CMP-260908-2117 <b>AC-1</b>: 参照元が割当の正本
 *       {@code shift_slots.assigned_user_ids} であり、{@code shift_assignments} を見ない。
 *       手動割当は JSON 列にしか書かれないため、旧実装では本人に一切表示されなかった。</li>
 *   <li>CMP-260908-2117 <b>AC-4</b>: JSON 参照へ移しても未公開シフト表は漏れない
 *       （旧実装の {@code status=CONFIRMED} という偶然の公開ガードが消えるため）。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("自分の確定シフト一覧（割当の正本は assigned_user_ids・公開境界を守る）")
class ShiftMyServiceTest {

    private static final Long USER_ID = 99L;
    private static final Long TEAM_ID = 1L;
    private static final LocalDate BASE_DATE = LocalDate.of(2026, 9, 8);
    /** PUBLISHED は publishedAt 必須（CMP-260903-0659）。 */
    private static final LocalDateTime PUBLISHED_AT = LocalDateTime.of(2026, 9, 1, 10, 0);

    @Mock
    private ShiftSlotRepository slotRepository;
    @Mock
    private ShiftScheduleRepository scheduleRepository;
    @Mock
    private ShiftPositionRepository positionRepository;
    @Mock
    private TeamRepository teamRepository;

    @InjectMocks
    private ShiftMyService shiftMyService;

    @Test
    @DisplayName("AC-1: 割当は shift_assignments でなく assigned_user_ids を引いて解決する")
    void 割当の正本はjson列である() {
        given(slotRepository.findAllAssignedToUser(USER_ID))
                .willReturn(List.of(slot(1L, 1L, BASE_DATE, LocalTime.NOON, null)));
        given(scheduleRepository.findAllById(anySet()))
                .willReturn(List.of(schedule(1L, ShiftScheduleStatus.PUBLISHED, PUBLISHED_AT)));
        given(teamRepository.findAllById(anySet())).willReturn(List.of());

        List<MyConfirmedSlotResponse> result = shiftMyService.getMyConfirmedSlots(USER_ID);

        assertThat(result).extracting(MyConfirmedSlotResponse::getSlotId).containsExactly(1L);
        verify(slotRepository).findAllAssignedToUser(USER_ID);
        // 旧経路（ID 一括取得での slot 復元）はもう使わない。
        verify(slotRepository, never()).findAllByIdIn(anySet());
    }

    @Test
    @DisplayName("AC-4: FULL の PUBLISHED と公開済み ARCHIVED だけを返す（未公開・MASKED は漏らさない）")
    void fullのシフト表だけを返す() {
        given(slotRepository.findAllAssignedToUser(USER_ID)).willReturn(List.of(
                slot(1L, 1L, BASE_DATE, LocalTime.of(9, 0), null),
                slot(2L, 2L, BASE_DATE, LocalTime.of(10, 0), null),
                slot(3L, 3L, BASE_DATE, LocalTime.of(11, 0), null),
                slot(4L, 4L, BASE_DATE, LocalTime.of(12, 0), null),
                slot(5L, 5L, BASE_DATE, LocalTime.of(13, 0), null),
                slot(6L, 6L, BASE_DATE, LocalTime.of(14, 0), null)));
        given(scheduleRepository.findAllById(anySet())).willReturn(List.of(
                schedule(1L, ShiftScheduleStatus.DRAFT, null),
                schedule(2L, ShiftScheduleStatus.COLLECTING, null),
                schedule(3L, ShiftScheduleStatus.ADJUSTING, null),
                schedule(4L, ShiftScheduleStatus.PUBLISHED, PUBLISHED_AT),
                schedule(5L, ShiftScheduleStatus.ARCHIVED, null),
                schedule(6L, ShiftScheduleStatus.ARCHIVED, LocalDateTime.of(2026, 9, 1, 9, 0))));
        given(teamRepository.findAllById(anySet())).willReturn(List.of());

        List<MyConfirmedSlotResponse> result = shiftMyService.getMyConfirmedSlots(USER_ID);

        assertThat(result).extracting(MyConfirmedSlotResponse::getScheduleId)
                .containsExactly(4L, 6L);
        verify(scheduleRepository).findAllById(anySet());
        verify(teamRepository).findAllById(anySet());
        verify(positionRepository, never()).findAllById(anySet());
    }

    @Test
    @DisplayName("割当枠が無ければ空配列を返し、後続リポジトリを呼ばない")
    void 割当がなければ後続リポジトリを呼ばない() {
        given(slotRepository.findAllAssignedToUser(USER_ID)).willReturn(List.of());

        assertThat(shiftMyService.getMyConfirmedSlots(USER_ID)).isEmpty();

        verifyNoInteractions(scheduleRepository, positionRepository, teamRepository);
    }

    @Test
    @DisplayName("枠に対応する schedule が欠損していれば fail-closed で除外する")
    void scheduleが欠損していれば除外する() {
        given(slotRepository.findAllAssignedToUser(USER_ID))
                .willReturn(List.of(slot(1L, 1L, BASE_DATE, LocalTime.NOON, null)));
        given(scheduleRepository.findAllById(anySet())).willReturn(List.of());
        given(teamRepository.findAllById(anySet())).willReturn(List.of());

        assertThat(shiftMyService.getMyConfirmedSlots(USER_ID)).isEmpty();
    }

    @Test
    @DisplayName("schedule status が null なら fail-closed で除外する")
    void statusがnullなら除外する() {
        given(slotRepository.findAllAssignedToUser(USER_ID))
                .willReturn(List.of(slot(1L, 1L, BASE_DATE, LocalTime.NOON, null)));
        given(scheduleRepository.findAllById(anySet()))
                .willReturn(List.of(schedule(1L, null, null)));
        given(teamRepository.findAllById(anySet())).willReturn(List.of());

        assertThat(shiftMyService.getMyConfirmedSlots(USER_ID)).isEmpty();
    }

    @Test
    @DisplayName("position 未設定でも公開済み割当を返し、positionName は null のままにする")
    void position未設定を保持する() {
        given(slotRepository.findAllAssignedToUser(USER_ID))
                .willReturn(List.of(slot(1L, 1L, BASE_DATE, LocalTime.NOON, null)));
        given(scheduleRepository.findAllById(anySet()))
                .willReturn(List.of(schedule(1L, ShiftScheduleStatus.PUBLISHED, PUBLISHED_AT)));
        given(teamRepository.findAllById(anySet())).willReturn(List.of());

        List<MyConfirmedSlotResponse> result = shiftMyService.getMyConfirmedSlots(USER_ID);

        assertThat(result).singleElement()
                .extracting(MyConfirmedSlotResponse::getPositionName)
                .isNull();
        verifyNoInteractions(positionRepository);
    }

    @Test
    @DisplayName("複数の position を一括取得してそれぞれの名称を返す")
    void position名を一括取得する() {
        given(slotRepository.findAllAssignedToUser(USER_ID)).willReturn(List.of(
                slot(1L, 1L, BASE_DATE, LocalTime.NOON, 10L),
                slot(2L, 2L, BASE_DATE, LocalTime.of(13, 0), 20L)));
        given(scheduleRepository.findAllById(anySet())).willReturn(List.of(
                schedule(1L, ShiftScheduleStatus.PUBLISHED, PUBLISHED_AT),
                schedule(2L, ShiftScheduleStatus.PUBLISHED, PUBLISHED_AT)));
        given(teamRepository.findAllById(anySet())).willReturn(List.of());
        given(positionRepository.findAllById(anySet()))
                .willReturn(List.of(position(10L, "受付"), position(20L, "会計")));

        List<MyConfirmedSlotResponse> result = shiftMyService.getMyConfirmedSlots(USER_ID);

        assertThat(result).extracting(MyConfirmedSlotResponse::getPositionName)
                .containsExactly("受付", "会計");
        verify(positionRepository).findAllById(anySet());
    }

    @Test
    @DisplayName("越境: 他チームのポジションを参照する既存枠は positionName なし（他チーム名を返さない）。自チームのポジション名は返す")
    void 他チームのポジション名は返さない() {
        given(slotRepository.findAllAssignedToUser(USER_ID)).willReturn(List.of(
                slot(1L, 1L, BASE_DATE, LocalTime.NOON, 10L),
                slot(2L, 2L, BASE_DATE, LocalTime.of(13, 0), 20L)));
        given(scheduleRepository.findAllById(anySet())).willReturn(List.of(
                schedule(1L, ShiftScheduleStatus.PUBLISHED, PUBLISHED_AT),
                schedule(2L, ShiftScheduleStatus.PUBLISHED, PUBLISHED_AT)));
        given(teamRepository.findAllById(anySet())).willReturn(List.of());
        ShiftPositionEntity foreign = ShiftPositionEntity.builder().teamId(TEAM_ID + 1).name("他チームの会計").build();
        ReflectionTestUtils.setField(foreign, "id", 20L);
        given(positionRepository.findAllById(anySet())).willReturn(List.of(position(10L, "受付"), foreign));

        List<MyConfirmedSlotResponse> result = shiftMyService.getMyConfirmedSlots(USER_ID);

        assertThat(result).extracting(MyConfirmedSlotResponse::getPositionName)
                .containsExactly("受付", null);
    }

    @Test
    @DisplayName("返却順は入力順によらず日付、開始時刻の昇順になる")
    void 日付と開始時刻で並べる() {
        given(slotRepository.findAllAssignedToUser(USER_ID)).willReturn(List.of(
                slot(1L, 1L, BASE_DATE.plusDays(1), LocalTime.of(9, 0), null),
                slot(2L, 2L, BASE_DATE, LocalTime.of(13, 0), null),
                slot(3L, 3L, BASE_DATE, LocalTime.of(8, 0), null)));
        given(scheduleRepository.findAllById(anySet())).willReturn(List.of(
                schedule(1L, ShiftScheduleStatus.PUBLISHED, PUBLISHED_AT),
                schedule(2L, ShiftScheduleStatus.PUBLISHED, PUBLISHED_AT),
                schedule(3L, ShiftScheduleStatus.PUBLISHED, PUBLISHED_AT)));
        given(teamRepository.findAllById(anySet())).willReturn(List.of());

        List<MyConfirmedSlotResponse> result = shiftMyService.getMyConfirmedSlots(USER_ID);

        assertThat(result).extracting(MyConfirmedSlotResponse::getSlotId)
                .containsExactly(3L, 2L, 1L);
    }

    private ShiftScheduleEntity schedule(
            Long id, ShiftScheduleStatus status, LocalDateTime publishedAt) {
        ShiftScheduleEntity schedule = ShiftScheduleEntity.builder()
                .teamId(TEAM_ID)
                .title("schedule-" + id)
                .status(status)
                .publishedAt(publishedAt)
                .build();
        ReflectionTestUtils.setField(schedule, "id", id);
        return schedule;
    }

    private ShiftPositionEntity position(Long id, String name) {
        ShiftPositionEntity position = ShiftPositionEntity.builder()
                .teamId(TEAM_ID)
                .name(name)
                .build();
        ReflectionTestUtils.setField(position, "id", id);
        return position;
    }

    private ShiftSlotEntity slot(Long id, Long scheduleId, LocalDate date, LocalTime startTime, Long positionId) {
        ShiftSlotEntity slot = ShiftSlotEntity.builder()
                .scheduleId(scheduleId)
                .slotDate(date)
                .startTime(startTime)
                .endTime(startTime.plusHours(1))
                .positionId(positionId)
                .assignedUserIds("[" + USER_ID + "]")
                .build();
        ReflectionTestUtils.setField(slot, "id", id);
        return slot;
    }
}
