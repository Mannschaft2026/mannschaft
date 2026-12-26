package com.mannschaft.app.shiftbudget.controller;

import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.shiftbudget.dto.ConsumptionSummaryResponse;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetSummaryFacade;
import com.mannschaft.app.shiftbudget.view.BudgetView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.SchemaProperty;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.converter.json.MappingJacksonValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * F08.7 シフト予算 集計 (consumption-summary) 専用コントローラー（Phase 9-δ 第3段で新設）。
 *
 * <p>マスター御裁可 Q7 により {@link ShiftBudgetAllocationController} から責務分離。
 * API パスは互換維持: {@code GET /api/v1/shift-budget/allocations/{id}/consumption-summary}。</p>
 *
 * <p>設計書 F08.7-shift_budget_team_owned §6.7 の消化サマリ。
 * {@link BudgetView} 階層を {@link MappingJacksonValue} 経由で切り替えることで、
 * フィールド単位のマスキング（個人別時給の漏洩防止）を実現する。</p>
 *
 * <p>権限による View 解決:</p>
 * <ul>
 *   <li>{@code BUDGET_ADMIN} 保有 → {@link BudgetView.BudgetAdmin}（全フィールド公開、{@code by_user} 含む）</li>
 *   <li>{@code BUDGET_VIEW} のみ → {@link BudgetView.BudgetViewer}（合計と警告。{@code by_user} は空で
 *       {@code BY_USER_HIDDEN}）</li>
 *   <li>組織の閲覧権限なし → Facade の Policy が 403 を返す</li>
 * </ul>
 *
 * <p>共通: {@code X-Organization-Id} ヘッダで組織スコープを強制（多テナント分離）。</p>
 */
@Slf4j
@RestController
@RequireFeature({"FEATURE_SHIFT_ENABLED", "FEATURE_EXTENDED_SCOPE_ENABLED"})
@RequestMapping("/api/v1/shift-budget/allocations")
@Tag(name = "シフト予算 集計 (F08.7)",
     description = "Phase 9-δ 第3段: 消化サマリ API (BUDGET_ADMIN/VIEW で View 切替)")
@RequiredArgsConstructor
public class ShiftBudgetSummaryController {

    private final ShiftBudgetSummaryFacade summaryFacade;

    /**
     * 指定 allocation の消化サマリを返す。
     *
     * <p>{@link MappingJacksonValue} で {@link BudgetView} を切替えることでフィールド単位のマスキングを行う。
     * 表示直前に実組織の所属と {@code BUDGET_VIEW} / {@code BUDGET_ADMIN} を再確認し、計算の途中で
     * ADMIN を失っていた場合は人別内訳を外した閲覧者用の応答にする。</p>
     *
     * <p>レスポンス形式は他 API と整合させるため {@code Map.of("data", ...)} で {@code data} ラップ。
     * {@link com.mannschaft.app.common.ApiResponse} は {@code @JsonView} を持たないため
     * {@link MappingJacksonValue} と組み合わせると全フィールドがフィルタアウトされてしまう
     * （Jackson 仕様: {@code DEFAULT_VIEW_INCLUSION=false} がプロジェクト既定）。
     * Map ベースの簡易 wrap で同等のレスポンス形状を維持する。</p>
     */
    @GetMapping("/{id}/consumption-summary")
    @Operation(summary = "シフト予算消化サマリを取得（人別の内訳は予算管理者のみ）")
    @ApiResponse(responseCode = "200", description = "消化サマリ",
            content = @Content(mediaType = "application/json", schema = @Schema(type = "object"),
                    schemaProperties = @SchemaProperty(name = "data",
                            schema = @Schema(implementation = ConsumptionSummaryResponse.class))))
    public MappingJacksonValue getConsumptionSummary(
            @RequestHeader("X-Organization-Id") Long organizationId,
            @PathVariable("id") Long id) {
        ConsumptionSummaryResponse response = summaryFacade.getConsumptionSummary(organizationId, id);
        // 表示直前もFacadeのPolicyで実所属・VIEW・ADMINを再確認する。
        boolean budgetAdmin = summaryFacade.requireViewAndDetectAdmin(organizationId);
        Class<?> view = budgetAdmin ? BudgetView.BudgetAdmin.class : BudgetView.BudgetViewer.class;
        if (!budgetAdmin) {
            response = response.withByUserHidden();
        }

        // ApiResponse 互換の {"data": {...}} 形状を保ちつつ @JsonView を効かせるため Map で wrap
        MappingJacksonValue jacksonValue = new MappingJacksonValue(Map.of("data", response));
        jacksonValue.setSerializationView(view);
        return jacksonValue;
    }

}
