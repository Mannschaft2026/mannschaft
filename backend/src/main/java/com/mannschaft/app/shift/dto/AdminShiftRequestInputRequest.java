package com.mannschaft.app.shift.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.time.LocalDate;

/**
 * シフト管理者がメンバーのシフト希望を新規入力するリクエスト DTO（CMP-261204-2259）。
 *
 * <p>本人の提出（{@link CreateShiftRequestRequest}）に「誰の希望か」（{@code userId}）を足した形。
 * 契約にない項目は 400 で拒否する（{@link StrictShiftRequest}）。</p>
 */
@Getter
@RequiredArgsConstructor
public class AdminShiftRequestInputRequest implements StrictShiftRequest {

    @NotNull
    private final Long scheduleId;

    /** 希望を入力する対象メンバーのユーザー ID（シフト表のチームの現役メンバー。SUPPORTER 不可）。 */
    @NotNull
    private final Long userId;

    /** 枠 ID。同じ日に枠が複数あるときは枠ごとに 1 件。null は日単位の希望。 */
    private final Long slotId;

    @NotNull
    private final LocalDate slotDate;

    @NotNull
    private final String preference;

    @Size(max = 200)
    private final String note;
}
