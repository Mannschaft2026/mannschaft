package com.mannschaft.app.shift.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

/** 作成者が選択日の希望と勤務可能時間を読むための候補情報。集計・金額・割当更新は含まない。 */
public record ShiftAuthoringCandidatesResponse(LocalDate date, List<Candidate> candidates) {
    /** 現役メンバーの希望。未提出でも候補に含める。 */
    @Schema(name = "ShiftAuthoringCandidate")
    public record Candidate(Long userId, @Schema(nullable = true) String displayName,
                            List<SlotPreference> slotPreferences,
                            @Schema(nullable = true) Preference dayPreference,
                            @Schema(nullable = true) Availability defaultAvailability) { }

    /** 枠の時間を伴う希望。日跨ぎは開始日の情報として返す。 */
    @Schema(name = "ShiftAuthoringSlotPreference")
    public record SlotPreference(Long slotId, String preference, String note,
                                 LocalTime startTime, LocalTime endTime, boolean endsNextDay) { }

    /** 枠指定とは併存する日単位の希望。 */
    @Schema(name = "ShiftAuthoringPreference")
    public record Preference(String preference, String note) { }

    /** 選択日の曜日に保存されている勤務可能時間。未設定と休み希望を区別する。 */
    @Schema(name = "ShiftAuthoringAvailability")
    public record Availability(LocalTime startTime, LocalTime endTime, String preference, String note) { }
}
