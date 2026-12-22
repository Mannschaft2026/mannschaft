package com.mannschaft.app.todo.service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;

/**
 * シフト枠の勤務時刻の判定と、native クエリ結果の型変換（CMP-261202-1548）。
 *
 * <p>公開時の ToDo 作成・整合バッチ（{@link ShiftSlotTodoCreateService}）と、勤務終了後の自動完了・補正バッチ
 * （{@code ShiftSlotTodoCompletionBatchService}）で「勤務が終わったか」の判定を一箇所に揃える。</p>
 *
 * <p><b>生 SQL で時刻を比べない</b>: {@code hibernate.jdbc.time_zone=UTC} のため、Entity 経由で保存した
 * {@code shift_slots.start_time / end_time} の生の列値は 9 時間前にずれている。ここへ渡す時刻は Hibernate を通して得た
 * {@link LocalTime}（JST の壁時計）に限る。</p>
 */
public final class ShiftSlotWorkTime {

    private ShiftSlotWorkTime() {
    }

    /** 勤務の終了日時（JST の壁時計）。日跨ぎなら勤務日の翌日の終了時刻。 */
    public static LocalDateTime shiftEndAt(LocalDate slotDate, LocalTime endTime, boolean endsNextDay) {
        return slotDate.plusDays(endsNextDay ? 1 : 0).atTime(endTime);
    }

    /** 勤務が終わったか（終了日時が現在以前。終了時刻ちょうどは終了済み）。 */
    public static boolean hasEnded(LocalDate slotDate, LocalTime endTime, boolean endsNextDay, LocalDateTime nowJst) {
        return !shiftEndAt(slotDate, endTime, endsNextDay).isAfter(nowJst);
    }

    public static LocalDate toLocalDate(Object v) {
        if (v instanceof LocalDate d) {
            return d;
        }
        return ((java.sql.Date) v).toLocalDate();
    }

    public static boolean toBoolean(Object v) {
        if (v instanceof Boolean b) {
            return b;
        }
        return ((Number) v).intValue() != 0;
    }

    /** Hibernate を通した値（ゾーン変換で JST の壁時計に戻っている）を使う。生の列値はずれている。 */
    public static LocalTime toLocalTime(Object v) {
        if (v instanceof LocalTime t) {
            return t;
        }
        return ((java.sql.Time) v).toLocalTime();
    }
}
