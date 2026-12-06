package com.mannschaft.app.shift.dto;

import java.time.LocalDate;
import java.util.List;

/**
 * 労働基準法34条の休憩が足りない（メンバー, 勤務日）の警告（CMP-260909-2155・設計 F03.5 §11.3.6）。
 *
 * <p><b>警告であり、保存・公開は止めない</b>（マスター判断 2026-12-04）。シフト作成画面（ボード）が
 * 該当メンバー・日に注意を出すために使う。判定は BE に置き、Web とネイティブアプリで重複実装しない
 * （{@code backend/.claudecode.md} §2）。</p>
 *
 * @param code                 警告コード（{@link #BREAK_TIME_SHORTAGE} 固定）
 * @param userId               メンバー
 * @param workDate             勤務日（枠の {@code slot_date}＝始業日）
 * @param workMinutes          実労働（分。枠の長さの合計）
 * @param breakMinutes         休憩（分。同じ勤務日の枠どうしの隙間の合計）
 * @param requiredBreakMinutes 法定の最低休憩（6時間超は 45、8時間超は 60）
 * @param slotIds              その勤務日の枠 ID（始業順）
 */
public record ShiftBreakWarningResponse(
        String code,
        Long userId,
        LocalDate workDate,
        long workMinutes,
        long breakMinutes,
        int requiredBreakMinutes,
        List<Long> slotIds
) {

    /** 休憩不足の警告コード（エラーではないため {@code ShiftErrorCode} には置かない）。 */
    public static final String BREAK_TIME_SHORTAGE = "BREAK_TIME_SHORTAGE";
}
