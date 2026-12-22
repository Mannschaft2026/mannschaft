package com.mannschaft.app.shiftbudget.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonView;
import com.mannschaft.app.shiftbudget.view.BudgetView;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;

import java.math.BigDecimal;
import java.util.List;

/**
 * F08.7 消化サマリ レスポンス DTO。
 *
 * <p>設計書 F08.7-shift_budget_team_owned §6.7 の消化サマリ。</p>
 *
 * <p>レスポンスの形状:</p>
 * <ul>
 *   <li>{@code by_user} は組織の予算閲覧権限に対し、常に配列として利用者 ID と勤務日による消化内訳を返す。
 *       記録時給別の内訳は予算管理権限を持つ場合に返す</li>
 *   <li>{@code flags} は常に配列</li>
 *   <li>{@code alerts} は当該 allocation の警告全件 ({@code triggered_at DESC})、承認済 / 未承認 ともに含める</li>
 * </ul>
 *
 * <p>{@code status} 判定（4段階）:</p>
 * <ul>
 *   <li>{@code consumption_rate < 0.80} → {@code OK}</li>
 *   <li>{@code 0.80 ≤ rate < 1.00} → {@code WARN}</li>
 *   <li>{@code 1.00 ≤ rate < 1.20} → {@code EXCEEDED}</li>
 *   <li>{@code ≥ 1.20} → {@code SEVERE_EXCEEDED}</li>
 * </ul>
 *
 * <p>Phase 9-δ 第3段で {@code @JsonView} を本格化済。Controller が
 * {@link com.mannschaft.app.shiftbudget.view.BudgetView} を {@code MappingJacksonValue} 経由で
 * 切替えることでフィールド単位のマスキングを実現する。</p>
 */
@Builder(toBuilder = true)
public record ConsumptionSummaryResponse(

        @JsonView(BudgetView.Public.class)
        @JsonProperty("allocation_id")
        Long allocationId,

        @JsonView(BudgetView.BudgetViewer.class)
        @JsonProperty("allocated_amount")
        BigDecimal allocatedAmount,

        @JsonView(BudgetView.BudgetViewer.class)
        @JsonProperty("consumed_amount")
        BigDecimal consumedAmount,

        @JsonView(BudgetView.BudgetViewer.class)
        @JsonProperty("confirmed_amount")
        BigDecimal confirmedAmount,

        /** CMP-260909-2152 月次締め後の訂正による確定額の増減（訂正が無ければ 0）。consumed / confirmed は訂正後の値。 */
        @JsonView(BudgetView.BudgetViewer.class)
        @JsonProperty("correction_delta_total")
        BigDecimal correctionDeltaTotal,

        @JsonView(BudgetView.BudgetViewer.class)
        @JsonProperty("planned_amount")
        BigDecimal plannedAmount,

        @JsonView(BudgetView.BudgetViewer.class)
        @JsonProperty("remaining_amount")
        BigDecimal remainingAmount,

        @JsonView(BudgetView.BudgetViewer.class)
        @JsonProperty("consumption_rate")
        BigDecimal consumptionRate,

        @JsonView(BudgetView.Public.class)
        @JsonProperty("status")
        String status,

        @JsonView(BudgetView.Public.class)
        @JsonProperty("flags")
        List<String> flags,

        @JsonView(BudgetView.BudgetViewer.class)
        @JsonProperty("alerts")
        List<AlertResponse> alerts,

        @JsonView(BudgetView.BudgetViewer.class)
        @JsonProperty("by_user")
        @Schema(description = "人別および勤務日・通貨別の消化。記録時給別の内訳は予算管理権限を持つ場合に返す。")
        List<UserConsumptionDto> byUser
) {
}
