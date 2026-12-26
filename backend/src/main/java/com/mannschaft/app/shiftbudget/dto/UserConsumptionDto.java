package com.mannschaft.app.shiftbudget.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonView;
import com.mannschaft.app.shiftbudget.view.BudgetView;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;

import java.math.BigDecimal;
import java.util.List;

/**
 * F08.7 ユーザー別消化額 DTO。
 *
 * <p>設計書 F08.7-shift_budget_team_owned §6.7 の人別・勤務日別内訳。</p>
 *
 * <p>消化サマリでは組織の {@code BUDGET_ADMIN} にだけ返す（仕様 AC-D05。閲覧者の {@code by_user} は空配列）。
 * 記録時給別の内訳は {@link BudgetView.BudgetAdmin} でも保護する。</p>
 *
 * @param userId ユーザーID
 * @param currency 内訳の通貨（消化記録の通貨）。内訳に複数の通貨が混在するときは null
 * @param amount 消化額（内訳の金額の和）
 * @param hours  勤務時間
 * @param workDateBreakdown 勤務日・通貨別の内訳（勤務日・通貨の昇順）
 * @param rateBreakdown 記録時給別の内訳（時給の昇順）
 * @param addedCount    締め後に追加した明細のうち有効な件数（amount / hours に含まれる）
 * @param addedAmount   同、金額
 */
@Builder
public record UserConsumptionDto(

        @JsonView(BudgetView.BudgetViewer.class)
        @JsonProperty("user_id")
        Long userId,

        @JsonView(BudgetView.BudgetViewer.class)
        @JsonProperty("currency")
        // 内訳に通貨が混在するときは null（OpenAPI 3.1 では nullable ではなく types で null を宣言する）
        @Schema(types = {"string", "null"})
        String currency,

        @JsonView(BudgetView.BudgetViewer.class)
        @JsonProperty("amount")
        BigDecimal amount,

        @JsonView(BudgetView.BudgetViewer.class)
        @JsonProperty("hours")
        BigDecimal hours,

        @JsonView(BudgetView.BudgetViewer.class)
        @JsonProperty("work_date_breakdown")
        List<WorkDateConsumptionDto> workDateBreakdown,

        @JsonView(BudgetView.BudgetAdmin.class)
        @JsonProperty("rate_breakdown")
        @Schema(description = "記録時給別の内訳。予算管理権限を持つ場合に返す。")
        List<HourlyRateConsumptionDto> rateBreakdown,

        @JsonView(BudgetView.BudgetAdmin.class)
        @JsonProperty("added_count")
        int addedCount,

        @JsonView(BudgetView.BudgetAdmin.class)
        @JsonProperty("added_amount")
        BigDecimal addedAmount
) {
    public UserConsumptionDto {
        workDateBreakdown = workDateBreakdown == null ? List.of() : List.copyOf(workDateBreakdown);
        rateBreakdown = rateBreakdown == null ? List.of() : List.copyOf(rateBreakdown);
        addedAmount = addedAmount == null ? BigDecimal.ZERO : addedAmount;
    }
}
