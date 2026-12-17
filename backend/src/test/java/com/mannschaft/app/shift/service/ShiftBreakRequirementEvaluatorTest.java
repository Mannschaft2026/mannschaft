package com.mannschaft.app.shift.service;

import com.mannschaft.app.shift.service.ShiftBreakRequirementEvaluator.AssignedShift;
import com.mannschaft.app.shift.service.ShiftBreakRequirementEvaluator.BreakShortage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 労働基準法34条の休憩判定（CMP-260909-2155）の単体テスト。
 *
 * <p>設計 F03.5 §11.3.6。休憩は「同じメンバーの同じ勤務日の割当枠どうしの隙間」として表現される。
 * 実労働（枠の長さの合計）が6時間を超えるなら45分、8時間を超えるなら60分の隙間の合計が要る。
 * ちょうど6時間・8時間は「超える」に当たらない。</p>
 */
@DisplayName("ShiftBreakRequirementEvaluator（労基法34条の休憩判定）")
class ShiftBreakRequirementEvaluatorTest {

    private static final LocalDate DAY = LocalDate.of(2026, 3, 2);
    private static final LocalDate NEXT = LocalDate.of(2026, 3, 3);
    private static final long USER = 10L;
    private static final long OTHER_USER = 11L;

    private long nextSlotId = 1;

    private AssignedShift shift(LocalDate date, String start, String end) {
        return shift(USER, date, start, end, false);
    }

    private AssignedShift shift(long userId, LocalDate date, String start, String end, boolean endsNextDay) {
        return new AssignedShift(nextSlotId++, userId, date, LocalTime.parse(start), LocalTime.parse(end), endsNextDay);
    }

    private static List<BreakShortage> evaluate(AssignedShift... shifts) {
        return ShiftBreakRequirementEvaluator.evaluate(new ArrayList<>(List.of(shifts)));
    }

    @Nested
    @DisplayName("必要な休憩の閾値（AC-1・AC-2・AC-3 境界値）")
    class Threshold {

        @Test
        @DisplayName("実労働ちょうど6時間は休憩0分でも警告しない（6時間を「超える」ではない）")
        void 六時間ちょうどは警告なし() {
            assertThat(evaluate(shift(DAY, "09:00", "15:00"))).isEmpty();
        }

        @Test
        @DisplayName("実労働6時間15分・休憩0分は45分不足として警告する")
        void 六時間超で休憩なしは45分の警告() {
            List<BreakShortage> result = evaluate(shift(DAY, "09:00", "15:15"));

            assertThat(result).hasSize(1);
            BreakShortage w = result.get(0);
            assertThat(w.userId()).isEqualTo(USER);
            assertThat(w.workDate()).isEqualTo(DAY);
            assertThat(w.workMinutes()).isEqualTo(375);
            assertThat(w.breakMinutes()).isZero();
            assertThat(w.requiredBreakMinutes()).isEqualTo(45);
        }

        @Test
        @DisplayName("実労働6時間超で休憩30分は警告、休憩45分ちょうどなら警告しない")
        void 六時間超は45分ちょうどで充足() {
            assertThat(evaluate(shift(DAY, "09:00", "12:00"), shift(DAY, "12:30", "15:45")))
                    .singleElement()
                    .satisfies(w -> {
                        assertThat(w.workMinutes()).isEqualTo(375);
                        assertThat(w.breakMinutes()).isEqualTo(30);
                        assertThat(w.requiredBreakMinutes()).isEqualTo(45);
                    });
            assertThat(evaluate(shift(DAY, "09:00", "12:00"), shift(DAY, "12:45", "16:00"))).isEmpty();
        }

        @Test
        @DisplayName("実労働ちょうど8時間は45分で足りる（8時間を「超える」ではない）")
        void 八時間ちょうどは45分で足りる() {
            assertThat(evaluate(shift(DAY, "09:00", "13:00"), shift(DAY, "13:45", "17:45"))).isEmpty();
        }

        @Test
        @DisplayName("実労働ちょうど8時間で休憩30分は45分不足として警告する")
        void 八時間ちょうどで休憩30分は45分の警告() {
            assertThat(evaluate(shift(DAY, "09:00", "13:00"), shift(DAY, "13:30", "17:30")))
                    .singleElement()
                    .satisfies(w -> {
                        assertThat(w.workMinutes()).isEqualTo(480);
                        assertThat(w.breakMinutes()).isEqualTo(30);
                        assertThat(w.requiredBreakMinutes()).isEqualTo(45);
                    });
        }

        @Test
        @DisplayName("実労働8時間15分で休憩45分は60分不足として警告する")
        void 八時間超で休憩45分は60分の警告() {
            assertThat(evaluate(shift(DAY, "09:00", "13:00"), shift(DAY, "13:45", "18:00")))
                    .singleElement()
                    .satisfies(w -> {
                        assertThat(w.workMinutes()).isEqualTo(495);
                        assertThat(w.breakMinutes()).isEqualTo(45);
                        assertThat(w.requiredBreakMinutes()).isEqualTo(60);
                    });
        }

        @Test
        @DisplayName("実労働8時間超で休憩60分ちょうどなら警告しない")
        void 八時間超は60分ちょうどで充足() {
            assertThat(evaluate(shift(DAY, "09:00", "13:00"), shift(DAY, "14:00", "18:15"))).isEmpty();
        }

        @Test
        @DisplayName("必要な休憩の分数: 6時間以下0・6時間超45・8時間超60")
        void 必要な休憩の分数() {
            assertThat(ShiftBreakRequirementEvaluator.requiredBreakMinutes(360)).isZero();
            assertThat(ShiftBreakRequirementEvaluator.requiredBreakMinutes(361)).isEqualTo(45);
            assertThat(ShiftBreakRequirementEvaluator.requiredBreakMinutes(480)).isEqualTo(45);
            assertThat(ShiftBreakRequirementEvaluator.requiredBreakMinutes(481)).isEqualTo(60);
        }
    }

    @Nested
    @DisplayName("労働時間と休憩の数え方（AC-4）")
    class Counting {

        @Test
        @DisplayName("設計の典型例 12:00-15:00 と 16:00-20:00 は実労働7時間・休憩60分で警告しない")
        void 典型例は警告なし() {
            assertThat(evaluate(shift(DAY, "12:00", "15:00"), shift(DAY, "16:00", "20:00"))).isEmpty();
        }

        @Test
        @DisplayName("拘束時間ではなく実労働で判定する: 09:00-15:00 と 16:00-18:00 は拘束9時間だが実労働8時間なので45分で足りる")
        void 拘束ではなく実労働で判定() {
            assertThat(evaluate(shift(DAY, "09:00", "15:00"), shift(DAY, "16:00", "18:00"))).isEmpty();
        }

        @Test
        @DisplayName("隙間なく接する枠（隙間0分）は一続きの勤務で休憩0分として数える")
        void 接する枠は休憩0分() {
            assertThat(evaluate(shift(DAY, "09:00", "12:00"), shift(DAY, "12:00", "16:00")))
                    .singleElement()
                    .satisfies(w -> {
                        assertThat(w.workMinutes()).isEqualTo(420);
                        assertThat(w.breakMinutes()).isZero();
                    });
        }

        @Test
        @DisplayName("複数の隙間は合計して休憩として数える（分割付与。30分＋30分＝60分）")
        void 複数の隙間は合計する() {
            assertThat(evaluate(
                    shift(DAY, "08:00", "11:00"),
                    shift(DAY, "11:30", "14:30"),
                    shift(DAY, "15:00", "17:30"))).isEmpty();
        }

        @Test
        @DisplayName("警告には該当する枠IDを開始時刻順で載せる（入力順に依らない）")
        void 枠IDを開始時刻順で返す() {
            AssignedShift late = shift(DAY, "13:15", "17:30");
            AssignedShift early = shift(DAY, "09:00", "13:00");

            assertThat(evaluate(late, early))
                    .singleElement()
                    .satisfies(w -> assertThat(w.slotIds()).containsExactly(early.slotId(), late.slotId()));
        }

        @Test
        @DisplayName("移行前のデータに残る重なった枠は二重に数えない（和集合で実労働を数える）")
        void 重なりは二重に数えない() {
            assertThat(evaluate(shift(DAY, "09:00", "13:00"), shift(DAY, "12:00", "15:00")))
                    .as("実労働は 09:00-15:00 の6時間ちょうど。7時間とは数えない")
                    .isEmpty();
        }

        @Test
        @DisplayName("割当が無ければ警告も無い")
        void 空なら空() {
            assertThat(ShiftBreakRequirementEvaluator.evaluate(List.of())).isEmpty();
        }
    }

    @Nested
    @DisplayName("勤務日の区切り（AC-5 日をまたぐ枠）")
    class WorkDay {

        @Test
        @DisplayName("日をまたぐ枠 22:00-翌07:00 は開始日の勤務として9時間・休憩0分で60分の警告")
        void 日またぎ枠は開始日に数える() {
            assertThat(evaluate(shift(USER, DAY, "22:00", "07:00", true)))
                    .singleElement()
                    .satisfies(w -> {
                        assertThat(w.workDate()).isEqualTo(DAY);
                        assertThat(w.workMinutes()).isEqualTo(540);
                        assertThat(w.requiredBreakMinutes()).isEqualTo(60);
                    });
        }

        @Test
        @DisplayName("日をまたいで隙間なく続く翌日の枠は開始日の勤務に連結する（18:00-24:00 と 翌00:00-03:00 は9時間）")
        void 隙間なく続く翌日の枠は連結() {
            assertThat(evaluate(shift(USER, DAY, "18:00", "00:00", true), shift(NEXT, "00:00", "03:00")))
                    .singleElement()
                    .satisfies(w -> {
                        assertThat(w.workDate()).isEqualTo(DAY);
                        assertThat(w.workMinutes()).isEqualTo(540);
                        assertThat(w.breakMinutes()).isZero();
                        assertThat(w.slotIds()).hasSize(2);
                    });
        }

        @Test
        @DisplayName("日をまたいで隙間がある翌日の枠は別の勤務日（20:00-翌02:00 と 翌03:00-07:00 はどちらも6時間以下）")
        void 隙間のある翌日の枠は別の日() {
            assertThat(evaluate(shift(USER, DAY, "20:00", "02:00", true), shift(NEXT, "03:00", "07:00"))).isEmpty();
        }

        @Test
        @DisplayName("別の日の枠は合算しない（各日6時間ちょうど）")
        void 別の日は合算しない() {
            assertThat(evaluate(shift(DAY, "09:00", "15:00"), shift(NEXT, "09:00", "15:00"))).isEmpty();
        }

        @Test
        @DisplayName("移行前の end<=start の行は翌日終了とみなす（重なり判定と同じ解釈）")
        void 移行前の日跨ぎ行() {
            assertThat(evaluate(shift(USER, DAY, "22:00", "05:00", false)))
                    .singleElement()
                    .satisfies(w -> assertThat(w.workMinutes()).isEqualTo(420));
        }
    }

    @Nested
    @DisplayName("メンバーの区別（AC-6）")
    class Members {

        @Test
        @DisplayName("別のメンバーの枠は混ぜない。結果は勤務日→メンバーIDの順")
        void メンバーごとに判定() {
            List<BreakShortage> result = evaluate(
                    shift(OTHER_USER, DAY, "09:00", "16:00", false),
                    shift(USER, NEXT, "09:00", "16:00", false),
                    shift(USER, DAY, "09:00", "16:00", false),
                    shift(OTHER_USER, DAY, "16:30", "17:30", false));

            assertThat(result).extracting(BreakShortage::workDate, BreakShortage::userId)
                    .containsExactly(
                            org.assertj.core.groups.Tuple.tuple(DAY, USER),
                            org.assertj.core.groups.Tuple.tuple(DAY, OTHER_USER),
                            org.assertj.core.groups.Tuple.tuple(NEXT, USER));
            assertThat(result.get(1).workMinutes()).as("他人の枠は混ざらず、本人の2本だけで8時間").isEqualTo(480);
            assertThat(result.get(1).breakMinutes()).isEqualTo(30);
        }
    }
}
