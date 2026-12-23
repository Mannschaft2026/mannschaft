package com.mannschaft.app.shiftbudget.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonView;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetAllocationEntity;
import com.mannschaft.app.shiftbudget.view.BudgetView;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * F08.7 シフト予算割当 レスポンス DTO。
 *
 * <p>設計書 F08.7 (v1.2) §6.2.1 / §9.3 に準拠。</p>
 *
 * <p>{@code @JsonView} による段階的マスキング:</p>
 * <ul>
 *   <li>{@link BudgetView.Public} — 識別子・スコープ・期間（金額情報無し）</li>
 *   <li>{@link BudgetView.BudgetViewer} — 金額情報を解禁</li>
 * </ul>
 */
@Builder(toBuilder = true)
public record AllocationResponse(

        @JsonView(BudgetView.Public.class)
        @JsonProperty("id")
        Long id,

        @JsonView(BudgetView.Public.class)
        @JsonProperty("organization_id")
        Long organizationId,

        @JsonView(BudgetView.Public.class)
        @JsonProperty("team_id")
        Long teamId,

        @JsonView(BudgetView.Public.class)
        @JsonProperty("project_id")
        Long projectId,

        @JsonView(BudgetView.Public.class)
        @JsonProperty("fiscal_year_id")
        Long fiscalYearId,

        @JsonView(BudgetView.Public.class)
        @JsonProperty("budget_category_id")
        Long budgetCategoryId,

        @JsonView(BudgetView.Public.class)
        @JsonProperty("period_start")
        LocalDate periodStart,

        @JsonView(BudgetView.Public.class)
        @JsonProperty("period_end")
        LocalDate periodEnd,

        @JsonView(BudgetView.BudgetViewer.class)
        @JsonProperty("allocated_amount")
        BigDecimal allocatedAmount,

        @JsonView(BudgetView.BudgetViewer.class)
        @JsonProperty("consumed_amount")
        BigDecimal consumedAmount,

        /**
         * 確定額 = 生存 CONFIRMED 消化の合計（CMP-260910-1558）。
         * 割当削除の可否判定と同じ定義から導く。集計列 {@code confirmed_amount} の写しは使わない。
         */
        @JsonView(BudgetView.BudgetViewer.class)
        @JsonProperty("confirmed_amount")
        BigDecimal confirmedAmount,

        /**
         * 生存 CONFIRMED 消化の件数（CMP-260910-1558）。1 件以上なら割当は削除できない
         * （{@code SHIFT_BUDGET_013}）。管理画面はこの件数から確定済み消化の一覧・解除へ誘導する。
         */
        @JsonView(BudgetView.BudgetViewer.class)
        @JsonProperty("confirmed_consumption_count")
        Long confirmedConsumptionCount,

        @JsonView(BudgetView.Public.class)
        @JsonProperty("currency")
        String currency,

        /**
         * CMP-260909-2152 月次締め後の訂正による確定額の増減（訂正が無ければ 0）。
         * consumed_amount / confirmed_amount は訂正後の値で、これは締めた時点からの差額。
         */
        @JsonView(BudgetView.BudgetViewer.class)
        @JsonProperty("correction_delta_total")
        BigDecimal correctionDeltaTotal,

        @JsonView(BudgetView.BudgetViewer.class)
        @JsonProperty("note")
        String note,

        @JsonView(BudgetView.Public.class)
        @JsonProperty("created_by")
        Long createdBy,

        @JsonView(BudgetView.Public.class)
        @JsonProperty("version")
        Long version,

        @JsonView(BudgetView.Public.class)
        @JsonProperty("created_at")
        LocalDateTime createdAt,

        @JsonView(BudgetView.Public.class)
        @JsonProperty("updated_at")
        LocalDateTime updatedAt,

        /**
         * CMP-260909-2152（Codex r5 P1）生存 CONFIRMED 消化を明細ごとに円へ丸めた合計。応答には出さない（訂正後の
         * 消化額の予定額部分を、明細ごとに円で丸めて加減算される消化額キャッシュと同じ丸め単位で出すための内部値）。
         * 割当の読取と同じ TX で集計する。
         */
        @JsonIgnore
        @Schema(hidden = true)
        BigDecimal confirmedYenAmount
) {

    /**
     * 新規作成直後の割当を変換する（消化はまだ 1 件も無いので確定は 0 件・0 円）。
     */
    public static AllocationResponse from(ShiftBudgetAllocationEntity entity) {
        return from(entity, 0L, BigDecimal.ZERO);
    }

    /**
     * Entity と、生存 CONFIRMED 消化の件数・合計・明細ごとに円へ丸めた合計からレスポンス DTO に変換する。
     */
    public static AllocationResponse from(ShiftBudgetAllocationEntity entity,
                                          long confirmedConsumptionCount,
                                          BigDecimal confirmedAmount,
                                          BigDecimal confirmedYenAmount) {
        return from(entity, confirmedConsumptionCount, confirmedAmount).toBuilder()
                .confirmedYenAmount(confirmedYenAmount)
                .build();
    }

    /**
     * Entity と、生存 CONFIRMED 消化の件数・合計からレスポンス DTO に変換する（CMP-260910-1558）。
     */
    public static AllocationResponse from(ShiftBudgetAllocationEntity entity,
                                          long confirmedConsumptionCount,
                                          BigDecimal confirmedAmount) {
        return AllocationResponse.builder()
                .id(entity.getId())
                .organizationId(entity.getOrganizationId())
                .teamId(entity.getTeamId())
                .projectId(entity.getProjectId())
                .fiscalYearId(entity.getFiscalYearId())
                .budgetCategoryId(entity.getBudgetCategoryId())
                .periodStart(entity.getPeriodStart())
                .periodEnd(entity.getPeriodEnd())
                .allocatedAmount(entity.getAllocatedAmount())
                .consumedAmount(entity.getConsumedAmount())
                .confirmedAmount(confirmedAmount)
                .confirmedConsumptionCount(confirmedConsumptionCount)
                .currency(entity.getCurrency())
                .correctionDeltaTotal(BigDecimal.ZERO)
                .note(entity.getNote())
                .createdBy(entity.getCreatedBy())
                .version(entity.getVersion())
                .createdAt(entity.getCreatedAt())
                .updatedAt(entity.getUpdatedAt())
                .confirmedYenAmount(BigDecimal.ZERO)
                .build();
    }
}
