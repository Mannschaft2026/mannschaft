package com.mannschaft.app.shiftbudget.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonView;
import com.mannschaft.app.shiftbudget.view.BudgetView;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * F08.7 消化サマリ レスポンス DTO。
 *
 * <p>設計書 F08.7-shift_budget_team_owned §6.7 の消化サマリ。</p>
 *
 * <p>レスポンスの形状:</p>
 * <ul>
 *   <li>{@code by_user} は常に配列。予算管理権限を持つ場合に利用者別・勤務日別・記録時給別の内訳を返し、
 *       持たない閲覧者には空配列を返す（仕様 AC-D05）</li>
 *   <li>{@code flags} は常に配列。内訳を隠した場合は {@code BY_USER_HIDDEN} を含む</li>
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
        @Schema(description = "人別・勤務日別・記録時給別の消化。予算管理権限を持たない閲覧者には空配列を返し、"
                + "flags に BY_USER_HIDDEN を入れる。")
        List<UserConsumptionDto> byUser
) {

    /** 人別内訳を隠したことを示すフラグ。 */
    public static final String BY_USER_HIDDEN = "BY_USER_HIDDEN";

    /**
     * 予算管理者でない閲覧者向けの応答にする（仕様 AC-D05）。{@code by_user} を空にして
     * {@link #BY_USER_HIDDEN} を立て、警告の確認者 ID も外して応答に利用者 ID を残さない。合計の値は変えない。
     */
    public ConsumptionSummaryResponse withByUserHidden() {
        List<String> hiddenFlags = new ArrayList<>(flags);
        if (!hiddenFlags.contains(BY_USER_HIDDEN)) {
            hiddenFlags.add(BY_USER_HIDDEN);
        }
        return toBuilder()
                .flags(List.copyOf(hiddenFlags))
                .alerts(alerts.stream().map(AlertResponse::withoutAcknowledger).toList())
                .byUser(List.of())
                .build();
    }
}
