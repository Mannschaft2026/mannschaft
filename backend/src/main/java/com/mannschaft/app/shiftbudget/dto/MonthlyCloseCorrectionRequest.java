package com.mannschaft.app.shiftbudget.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * CMP-260909-2152 月次締め後訂正の登録リクエスト（試練段階の骨格）。
 *
 * <p>kind は MODIFY / CANCEL / ADD。MODIFY・CANCEL は line_kind（ORIGINAL / ADDED）と
 * consumption_id または added_line_id で明細を特定する。ADD は user_id・work_date・hours・
 * hourly_rate（必須・サーバ再計算なし）と任意の slot_id / shift_id を受け取る。
 * ID は正の値、訂正番号は 0 以上をここで検査する（負の ID は 400。Codex r6 P2）。種別ごとの必須・金額の範囲・
 * 勤務枠なしのシフト単独指定の拒否は段取り役（{@code MonthlyShiftBudgetCorrectionCoordinator}）が検査する。
 * content（摘要）は利用者の自由記述、または画面が自動で付ける言語に依存しない摘要コード（{@code UNCOUNTED_SHIFT_ADD}
 * ＝締め後に未計上だった勤務の追加）。摘要コードは操作した人の言語の文言にせず保存し、表示する側で訳す。</p>
 */
public record MonthlyCloseCorrectionRequest(
        @JsonProperty("command_id") String commandId,
        @JsonProperty("expected_revision") @PositiveOrZero Long expectedRevision,
        @JsonProperty("kind") String kind,
        @JsonProperty("line_kind") String lineKind,
        @JsonProperty("consumption_id") @Positive Long consumptionId,
        @JsonProperty("added_line_id") String addedLineId,
        @JsonProperty("user_id") @Positive Long userId,
        @JsonProperty("work_date") LocalDate workDate,
        @JsonProperty("slot_id") @Positive Long slotId,
        @JsonProperty("shift_id") @Positive Long shiftId,
        @JsonProperty("hours") BigDecimal hours,
        @JsonProperty("hourly_rate") BigDecimal hourlyRate,
        @JsonProperty("content") String content,
        @JsonProperty("reason") String reason
) {
}
