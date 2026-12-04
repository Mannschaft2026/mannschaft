package com.mannschaft.app.shift.service;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 労働基準法34条の休憩の不足を検出する純粋な判定ロジック（CMP-260909-2155・設計 F03.5 §11.3.6）。
 *
 * <h2>判定規則</h2>
 * <ol>
 *   <li><b>休憩は「同じメンバーの同じ勤務日の割当枠どうしの隙間」</b>として表現される（§11.0.1 前提2。
 *       12:00-15:00 と 16:00-20:00 の2本なら、15:00-16:00 が休憩）。休憩の永続化は持たない。</li>
 *   <li><b>実労働</b>は勤務日の枠の長さの合計（拘束時間＝最初の始業から最後の終業までではない）。
 *       移行前のデータに重なった枠が残っていても二重に数えないよう、区間の和集合で数える。</li>
 *   <li><b>休憩</b>は勤務日の最初の始業から最後の終業までの拘束時間から実労働を引いた残り
 *       （＝枠どうしの隙間の合計。分割付与を認めるため合計で数える）。隙間は必ず勤務の途中にある。</li>
 *   <li>実労働が<b>6時間を超える</b>なら45分以上、<b>8時間を超える</b>なら60分以上の休憩が要る。
 *       ちょうど6時間・8時間は「超える」に当たらない（6時間ちょうどは休憩不要、8時間ちょうどは45分）。</li>
 *   <li><b>勤務日</b>は枠の {@code slot_date}（始業日）。日をまたぐ枠は開始日の勤務として数える
 *       （§11.3.3 の時間計算と同じ）。日をまたいで<b>隙間なく続く</b>翌日の枠は、継続勤務として開始日の勤務に
 *       連結する（継続勤務が2暦日にわたる場合は始業日の勤務とする通達の扱い。昭和63年1月1日基発第1号）。
 *       隙間のある翌日の枠は翌日の勤務。</li>
 *   <li>区間は半開区間 {@code [start, end)}。終了時刻の解釈は {@link ShiftAssignmentOverlapDetector} と同じ
 *       （{@code endsNextDay}、または移行前の {@code end <= start} の行は翌日終了）。</li>
 * </ol>
 *
 * <p>結果は<b>警告</b>であり、保存・公開を止めない（マスター判断 2026-12-04）。状態を持たないため
 * {@code static} なユーティリティとし、単体テストから直接叩けるようにする。</p>
 */
public final class ShiftBreakRequirementEvaluator {

    /** これを<b>超える</b>実労働に45分の休憩が要る（6時間）。 */
    public static final long SIX_HOURS_MINUTES = 6 * 60;

    /** これを<b>超える</b>実労働に60分の休憩が要る（8時間）。 */
    public static final long EIGHT_HOURS_MINUTES = 8 * 60;

    /** 6時間超の勤務に要る休憩（分）。 */
    public static final int BREAK_OVER_SIX_HOURS = 45;

    /** 8時間超の勤務に要る休憩（分）。 */
    public static final int BREAK_OVER_EIGHT_HOURS = 60;

    private ShiftBreakRequirementEvaluator() {
        // ユーティリティクラス
    }

    /**
     * 実労働の分数から、法定の休憩の最低分数を返す。
     *
     * @param workMinutes 実労働（分）
     * @return 6時間以下は0、6時間超8時間以下は45、8時間超は60
     */
    public static int requiredBreakMinutes(long workMinutes) {
        if (workMinutes > EIGHT_HOURS_MINUTES) {
            return BREAK_OVER_EIGHT_HOURS;
        }
        if (workMinutes > SIX_HOURS_MINUTES) {
            return BREAK_OVER_SIX_HOURS;
        }
        return 0;
    }

    /**
     * 割当の並びから、休憩が足りない（メンバー, 勤務日）を列挙する。
     *
     * @param shifts 割当（1要素＝1人の1枠。同じ枠に2人いれば2要素）
     * @return 休憩の不足（勤務日昇順 → メンバーID昇順）。不足が無ければ空
     */
    public static List<BreakShortage> evaluate(List<AssignedShift> shifts) {
        Map<Long, List<AssignedShift>> byUser = new LinkedHashMap<>();
        for (AssignedShift shift : shifts) {
            byUser.computeIfAbsent(shift.userId(), k -> new ArrayList<>()).add(shift);
        }
        List<BreakShortage> shortages = new ArrayList<>();
        for (Map.Entry<Long, List<AssignedShift>> entry : byUser.entrySet()) {
            for (WorkDay day : splitIntoWorkDays(entry.getValue())) {
                long workMinutes = day.workMinutes();
                long breakMinutes = day.spanMinutes() - workMinutes;
                int required = requiredBreakMinutes(workMinutes);
                if (breakMinutes < required) {
                    shortages.add(new BreakShortage(entry.getKey(), day.workDate, workMinutes, breakMinutes,
                            required, day.slotIds()));
                }
            }
        }
        shortages.sort(Comparator.comparing(BreakShortage::workDate).thenComparing(BreakShortage::userId));
        return shortages;
    }

    /** 1人の割当を始業順に並べ、勤務日のまとまりに分ける。 */
    private static List<WorkDay> splitIntoWorkDays(List<AssignedShift> userShifts) {
        List<Interval> intervals = userShifts.stream()
                .map(Interval::of)
                .sorted(Comparator.comparing((Interval i) -> i.shift().slotDate())
                        .thenComparingInt(Interval::startMinute)
                        .thenComparingInt(Interval::endMinute)
                        .thenComparing(i -> i.shift().slotId()))
                .toList();
        List<WorkDay> days = new ArrayList<>();
        WorkDay current = null;
        for (Interval interval : intervals) {
            boolean sameDay = current != null
                    && (interval.shift().slotDate().equals(current.workDate)
                    || interval.startOn(current.workDate) <= current.endMinute);
            if (!sameDay) {
                current = new WorkDay(interval.shift().slotDate());
                days.add(current);
            }
            current.add(interval);
        }
        return days;
    }

    /**
     * 判定の入力（1人の1枠）。
     *
     * @param slotId      枠ID
     * @param userId      割り当てられたメンバー
     * @param slotDate    枠の日付（日をまたぐ枠は開始日）
     * @param startTime   開始時刻
     * @param endTime     終了時刻
     * @param endsNextDay 翌日終了なら true
     */
    public record AssignedShift(Long slotId, Long userId, LocalDate slotDate, LocalTime startTime,
                                LocalTime endTime, boolean endsNextDay) {
    }

    /**
     * 休憩の不足。
     *
     * @param userId               メンバー
     * @param workDate             勤務日（始業日）
     * @param workMinutes          実労働（分）
     * @param breakMinutes         休憩＝枠どうしの隙間の合計（分）
     * @param requiredBreakMinutes 法定の最低休憩（45 または 60）
     * @param slotIds              その勤務日の枠ID（始業順）
     */
    public record BreakShortage(Long userId, LocalDate workDate, long workMinutes, long breakMinutes,
                                int requiredBreakMinutes, List<Long> slotIds) {
    }

    /**
     * 枠の時間帯を、壁時計のまま「枠の日付」と「その日の 0:00 からの分数」で表す
     * （ゾーンの無い日時型は使わない。docs/architecture/datetime_policy_utc_instant_vs_wallclock.md）。
     * 終了は翌日終了なら 1440 を足した分数。{@code endsNextDay}、または移行前の {@code end <= start} の行は翌日終了と
     * みなす（重なり判定 {@link ShiftAssignmentOverlapDetector} と同じ解釈）。
     */
    private record Interval(AssignedShift shift, int startMinute, int endMinute) {

        private static final int MINUTES_PER_DAY = 24 * 60;

        static Interval of(AssignedShift shift) {
            int start = minuteOfDay(shift.startTime());
            int end = minuteOfDay(shift.endTime());
            boolean nextDay = shift.endsNextDay() || !shift.endTime().isAfter(shift.startTime());
            return new Interval(shift, start, end + (nextDay ? MINUTES_PER_DAY : 0));
        }

        private static int minuteOfDay(LocalTime time) {
            return time.getHour() * 60 + time.getMinute();
        }

        /** 基準の勤務日の 0:00 からの開始分数。 */
        long startOn(LocalDate base) {
            return ChronoUnit.DAYS.between(base, shift.slotDate()) * MINUTES_PER_DAY + startMinute;
        }

        /** 基準の勤務日の 0:00 からの終了分数。 */
        long endOn(LocalDate base) {
            return ChronoUnit.DAYS.between(base, shift.slotDate()) * MINUTES_PER_DAY + endMinute;
        }
    }

    /** 1人の1勤務日。区間は始業順に追加され、分数はすべて勤務日の 0:00 起点で数える。 */
    private static final class WorkDay {

        private final LocalDate workDate;
        private final List<Interval> intervals = new ArrayList<>();
        private long endMinute = Long.MIN_VALUE;

        WorkDay(LocalDate workDate) {
            this.workDate = workDate;
        }

        void add(Interval interval) {
            intervals.add(interval);
            endMinute = Math.max(endMinute, interval.endOn(workDate));
        }

        /** 実労働（区間の和集合の長さ）。区間は始業順に並んでいる。 */
        long workMinutes() {
            long total = 0;
            long mergedStart = 0;
            long mergedEnd = Long.MIN_VALUE;
            for (Interval interval : intervals) {
                long start = interval.startOn(workDate);
                long end = interval.endOn(workDate);
                if (start > mergedEnd) {
                    if (mergedEnd != Long.MIN_VALUE) {
                        total += mergedEnd - mergedStart;
                    }
                    mergedStart = start;
                    mergedEnd = end;
                } else if (end > mergedEnd) {
                    mergedEnd = end;
                }
            }
            if (mergedEnd != Long.MIN_VALUE) {
                total += mergedEnd - mergedStart;
            }
            return total;
        }

        /** 拘束時間（最初の始業から最後の終業まで）。 */
        long spanMinutes() {
            return endMinute - intervals.get(0).startOn(workDate);
        }

        List<Long> slotIds() {
            return intervals.stream().map(i -> i.shift().slotId()).toList();
        }
    }
}
