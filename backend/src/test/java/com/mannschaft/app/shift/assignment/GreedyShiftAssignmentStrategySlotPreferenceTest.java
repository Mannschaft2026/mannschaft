package com.mannschaft.app.shift.assignment;

import com.mannschaft.app.shift.ShiftPreference;
import com.mannschaft.app.shift.dto.AssignmentParametersDto;
import com.mannschaft.app.shift.entity.ShiftRequestEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link GreedyShiftAssignmentStrategy} が希望を枠単位で参照することの単体テスト（CMP-260909-1143 残件）。
 *
 * <p>同じ日に枠が2つあり、同一ユーザーが枠ごとに違う希望を出したとき、
 * 日付キーで後勝ちに潰さず、それぞれの枠で自分の希望を引くこと。</p>
 */
@DisplayName("CMP-260909-1143 自動割当の希望参照は枠単位（UT）")
class GreedyShiftAssignmentStrategySlotPreferenceTest {

    private static final LocalDate DAY = LocalDate.of(2026, 3, 2);
    private static final Long USER = 101L;
    private static final Long SLOT_A = 1L;
    private static final Long SLOT_B = 2L;

    private final GreedyShiftAssignmentStrategy strategy = new GreedyShiftAssignmentStrategy();

    @Test
    @DisplayName("同日の枠A=PREFERRED・枠B=ABSOLUTE_REST（A が先に提出）: A のみ割当、B は除外")
    void 枠A希望_枠B絶対休み_提出順A先() {
        var result = assign(List.of(
                request(SLOT_A, DAY, ShiftPreference.PREFERRED),
                request(SLOT_B, DAY, ShiftPreference.ABSOLUTE_REST)));

        assertThat(result.proposals()).extracting(ProposedAssignment::slotId).containsExactly(SLOT_A);
    }

    @Test
    @DisplayName("同日の枠A=PREFERRED・枠B=ABSOLUTE_REST（B が先に提出）: 提出順に依存せず A のみ割当")
    void 枠A希望_枠B絶対休み_提出順B先() {
        var result = assign(List.of(
                request(SLOT_B, DAY, ShiftPreference.ABSOLUTE_REST),
                request(SLOT_A, DAY, ShiftPreference.PREFERRED)));

        assertThat(result.proposals()).extracting(ProposedAssignment::slotId).containsExactly(SLOT_A);
    }

    @Test
    @DisplayName("同日の枠A=ABSOLUTE_REST・枠B=PREFERRED: B のみ割当（枠ごとに別の希望を引く）")
    void 枠A絶対休み_枠B希望() {
        var result = assign(List.of(
                request(SLOT_A, DAY, ShiftPreference.ABSOLUTE_REST),
                request(SLOT_B, DAY, ShiftPreference.PREFERRED)));

        assertThat(result.proposals()).extracting(ProposedAssignment::slotId).containsExactly(SLOT_B);
    }

    @Test
    @DisplayName("日単位の希望（slotId=null）は枠指定の希望が無い枠へ日付でフォールバックする")
    void 日単位希望は枠指定が無い枠へフォールバック() {
        var result = assign(List.of(
                request(null, DAY, ShiftPreference.PREFERRED),
                request(SLOT_B, DAY, ShiftPreference.ABSOLUTE_REST)));

        // 枠A は日単位 PREFERRED を引いて割当、枠B は枠指定の ABSOLUTE_REST が日単位に優先して除外
        assertThat(result.proposals()).extracting(ProposedAssignment::slotId).containsExactly(SLOT_A);
    }

    @Test
    @DisplayName("日単位 ABSOLUTE_REST でも、枠指定 PREFERRED の枠には枠指定が優先して割当される")
    void 枠指定が日単位に優先する() {
        var result = assign(List.of(
                request(null, DAY, ShiftPreference.ABSOLUTE_REST),
                request(SLOT_A, DAY, ShiftPreference.PREFERRED)));

        assertThat(result.proposals()).extracting(ProposedAssignment::slotId).containsExactly(SLOT_A);
    }

    private AssignmentResult assign(List<ShiftRequestEntity> requests) {
        // 重ならない時間帯の2枠（重なり判定に引っかからない）。各枠の必要人数は 1
        List<ShiftSlotEntity> slots = List.of(
                slot(SLOT_A, 9, 12), slot(SLOT_B, 13, 16));
        return strategy.assign(new AssignmentContext(
                10L, slots, requests, List.of(), AssignmentParametersDto.defaults()));
    }

    private static ShiftSlotEntity slot(Long id, int startHour, int endHour) {
        ShiftSlotEntity slot = ShiftSlotEntity.builder()
                .scheduleId(10L)
                .slotDate(DAY)
                .startTime(LocalTime.of(startHour, 0))
                .endTime(LocalTime.of(endHour, 0))
                .requiredCount(1)
                .build();
        ReflectionTestUtils.setField(slot, "id", id);
        return slot;
    }

    private static ShiftRequestEntity request(Long slotId, LocalDate date, ShiftPreference preference) {
        return ShiftRequestEntity.builder()
                .scheduleId(10L)
                .userId(USER)
                .slotId(slotId)
                .slotDate(date)
                .preference(preference)
                .build();
    }
}
