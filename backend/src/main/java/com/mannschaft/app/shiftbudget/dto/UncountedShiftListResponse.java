package com.mannschaft.app.shiftbudget.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetUncountedShiftService;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 未計上勤務の応答（CMP-260909-2152）。締め済み期間で、枠×人が計上されていない勤務（締め後追加 ADD で
 * 計上済みの勤務を除く）。
 *
 * <p>β（AC21 ワンクリック追加）: 各行に追加（ADD）の初期値（時間・勤務日に有効な時給）と追加の可否を載せる。
 * 初期値は組織 BUDGET_ADMIN の閲覧者にだけ返し、BUDGET_VIEW のみの閲覧者には null にする
 * （消化サマリの人別・時給内訳が BUDGET_ADMIN 限定なのと揃える。2026-12-16 マスター御裁可）。</p>
 *
 * @param items    未計上の勤務
 * @param revision 締め記録の現在の訂正番号（ADD の expected_revision。締め後の訂正がまだ無ければ 0）
 */
public record UncountedShiftListResponse(
        @JsonProperty("items") List<UncountedShiftItem> items,
        @JsonProperty("revision") Long revision
) {

    /** 時給が未設定（または 0 以下）のため追加できない。 */
    public static final String REASON_HOURLY_RATE_MISSING = "HOURLY_RATE_MISSING";

    /** 勤務者が組織を離脱している（登録時の所属検査で必ず拒否される）ため追加できない。 */
    public static final String REASON_USER_NOT_MEMBER = "USER_NOT_MEMBER";

    /**
     * 未計上勤務の1件。
     *
     * @param slotId            勤務枠 ID
     * @param userId            担当者
     * @param workDate          勤務日
     * @param shiftScheduleId   シフトスケジュール ID（α の項目）
     * @param shiftId           シフト ID（ADD の shift_id。シフトスケジュール ID と同じ値）
     * @param hours             時間の初期値（BUDGET_ADMIN のみ）
     * @param hourlyRate        勤務日に有効な時給の初期値（BUDGET_ADMIN のみ。未設定は null）
     * @param addAvailable      締め後追加（ADD）できるか（BUDGET_ADMIN で時給が設定済み）
     * @param unavailableReason 追加できない理由コード（BUDGET_ADMIN のみ。勤務者が組織を離脱していれば USER_NOT_MEMBER、
     *                          時給未設定なら HOURLY_RATE_MISSING）
     */
    public record UncountedShiftItem(
            @JsonProperty("slot_id") Long slotId,
            @JsonProperty("user_id") Long userId,
            @JsonProperty("work_date") LocalDate workDate,
            @JsonProperty("shift_schedule_id") Long shiftScheduleId,
            @JsonProperty("shift_id") Long shiftId,
            @JsonProperty("hours") BigDecimal hours,
            @JsonProperty("hourly_rate") BigDecimal hourlyRate,
            @JsonProperty("add_available") Boolean addAvailable,
            @JsonProperty("unavailable_reason") String unavailableReason
    ) {
    }

    /**
     * 応答に変換する。
     *
     * @param budgetAdmin    閲覧者が組織 BUDGET_ADMIN か（偽なら初期値を伏せ、追加不可にする）
     * @param addableWorkers 組織に在籍する勤務者（BUDGET_ADMIN のとき。含まれない勤務者は追加不可）
     */
    public static UncountedShiftListResponse from(List<ShiftBudgetUncountedShiftService.UncountedShift> shifts,
                                                  long revision, boolean budgetAdmin,
                                                  java.util.Set<Long> addableWorkers) {
        return new UncountedShiftListResponse(shifts.stream()
                .map(s -> budgetAdmin ? s : s.withoutInitialValues())
                .map(s -> {
                    boolean notMember = budgetAdmin && !addableWorkers.contains(s.userId());
                    boolean rateMissing = budgetAdmin && s.hourlyRate() == null;
                    String reason = notMember ? REASON_USER_NOT_MEMBER : rateMissing ? REASON_HOURLY_RATE_MISSING : null;
                    return new UncountedShiftItem(s.slotId(), s.userId(), s.workDate(), s.scheduleId(), s.scheduleId(),
                            s.hours(), s.hourlyRate(), budgetAdmin && reason == null, reason);
                })
                .toList(), revision);
    }
}
