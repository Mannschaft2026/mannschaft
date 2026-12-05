package com.mannschaft.app.shiftbudget.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import java.time.LocalDate;

/**
 * F08.7 シフト予算 月次締め リクエスト DTO（API #11）。
 *
 * <p>設計書 F08.7 (v1.2) §6.1 #11 / §4.6 に準拠。</p>
 *
 * <p>{@code yearMonth} は ISO 8601 部分形式 ({@code "YYYY-MM"}) で受け取る。
 * 正規表現バリデーションで形式違反は 400 を返す（{@code java.time.YearMonth#parse} 例外で
 * 500 にならないよう事前に弾く）。</p>
 *
 * <p>CMP-260909-2152 r18 P2-2: {@code expected_period_start}／{@code expected_period_end} は利用者が確認ダイアログで見た期間の
 * 開始日・終了日（必須）。締め日変更と直列化する期間行の確定で照合し、食い違えば何も書き込まずに 409 SHIFT_BUDGET_034 を返す。</p>
 */
public record MonthlyCloseRequest(

        @JsonProperty("organization_id")
        @NotNull(message = "organization_id は必須です")
        Long organizationId,

        @JsonProperty("year_month")
        @NotNull(message = "year_month は必須です")
        @Pattern(regexp = "^\\d{4}-(0[1-9]|1[0-2])$",
                message = "year_month は YYYY-MM 形式で指定してください")
        String yearMonth,

        @JsonProperty("expected_period_start")
        @NotNull(message = "expected_period_start は必須です")
        LocalDate expectedPeriodStart,

        @JsonProperty("expected_period_end")
        @NotNull(message = "expected_period_end は必須です")
        LocalDate expectedPeriodEnd
) {
}
