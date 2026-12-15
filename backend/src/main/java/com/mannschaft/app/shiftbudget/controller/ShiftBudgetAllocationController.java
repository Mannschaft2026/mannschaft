package com.mannschaft.app.shiftbudget.controller;

import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.shiftbudget.dto.AllocationCreateRequest;
import com.mannschaft.app.shiftbudget.dto.ConfirmedConsumptionListResponse;
import com.mannschaft.app.shiftbudget.dto.ConfirmedConsumptionReleaseRequest;
import com.mannschaft.app.shiftbudget.dto.ConfirmedConsumptionReleaseResponse;
import com.mannschaft.app.shiftbudget.dto.AllocationListResponse;
import com.mannschaft.app.shiftbudget.dto.AllocationResponse;
import com.mannschaft.app.shiftbudget.dto.AllocationUpdateRequest;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetAllocationReadFacade;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetAllocationService;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConfirmedConsumptionService;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetAllocationOptionsService;
import com.mannschaft.app.shiftbudget.dto.ShiftBudgetAllocationOptionsResponse;
import com.mannschaft.app.todo.ProjectStatus;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * F08.7 シフト予算割当 コントローラー（Phase 9-β / API #1〜#4）。
 *
 * <p>API 一覧:</p>
 * <ul>
 *   <li>{@code GET    /api/v1/shift-budget/allocations} — 一覧</li>
 *   <li>{@code POST   /api/v1/shift-budget/allocations} — 作成</li>
 *   <li>{@code GET    /api/v1/shift-budget/allocations/{id}} — 詳細</li>
 *   <li>{@code PUT    /api/v1/shift-budget/allocations/{id}} — 更新（楽観ロック）</li>
 *   <li>{@code DELETE /api/v1/shift-budget/allocations/{id}} — 論理削除</li>
 *   <li>{@code GET    /api/v1/shift-budget/allocations/{id}/confirmed-consumptions} — 確定済み消化の一覧（CMP-260910-1558）</li>
 *   <li>{@code POST   /api/v1/shift-budget/allocations/{id}/confirmed-consumptions/release} — 会計未計上の確定済み消化の解除（CMP-260910-1558）</li>
 * </ul>
 *
 * <p>Phase 9-δ 第3段で {@code consumption-summary} は責務分離のため
 * {@link ShiftBudgetSummaryController} へ切り出し済（マスター御裁可 Q7）。</p>
 *
 * <p>共通: {@code X-Organization-Id} ヘッダで組織スコープを強制（多テナント分離）。</p>
 *
 * <p>権限:</p>
 * <ul>
 *   <li>一覧/詳細: {@code BUDGET_VIEW}</li>
 *   <li>作成/更新/削除: {@code BUDGET_ADMIN}（Phase 9-δ 第1段クリーンカットで {@code BUDGET_MANAGE} → {@code BUDGET_ADMIN}）</li>
 * </ul>
 */
@RestController
@RequireFeature({"FEATURE_SHIFT_ENABLED", "FEATURE_EXTENDED_SCOPE_ENABLED"})
@RequestMapping("/api/v1/shift-budget/allocations")
@Tag(name = "シフト予算割当 (F08.7)",
     description = "Phase 9-β: シフト予算割当 CRUD API")
@RequiredArgsConstructor
public class ShiftBudgetAllocationController {

    private final ShiftBudgetAllocationService allocationService;
    /** CMP-260909-2152: 一覧・詳細・更新・削除は段取り役経由（月次締め後の訂正を重ねる・旧締めの補完）。 */
    private final ShiftBudgetAllocationReadFacade readFacade;
    private final ShiftBudgetAllocationOptionsService optionsService;
    private final ShiftBudgetConfirmedConsumptionService confirmedConsumptionService;

    @GetMapping("/options")
    @Operation(summary = "シフト予算割当作成候補を取得")
    public ApiResponse<ShiftBudgetAllocationOptionsResponse> options(
            @RequestHeader("X-Organization-Id") Long organizationId,
            @Parameter(schema = @Schema(allowableValues = {"fiscalYears", "categories", "teams", "projects"}))
            @RequestParam String kind,
            @RequestParam(required = false) Long fiscalYearId,
            @Parameter(schema = @Schema(allowableValues = {"organization", "team"}, defaultValue = "organization")) @RequestParam(required = false) String projectScope,
            @RequestParam(required = false) Long teamId,
            @RequestParam(required = false) ProjectStatus status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.of(optionsService.options(organizationId, kind, fiscalYearId,
                projectScope, teamId, status, page, size));
    }

    @GetMapping
    @Operation(summary = "シフト予算割当の一覧を取得")
    public ApiResponse<AllocationListResponse> listAllocations(
            @RequestHeader("X-Organization-Id") Long organizationId,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "20") int size) {
        AllocationListResponse response = readFacade.list(organizationId, page, size);
        return ApiResponse.of(response);
    }

    @PostMapping
    @Operation(summary = "シフト予算割当を作成")
    public ResponseEntity<ApiResponse<AllocationResponse>> createAllocation(
            @RequestHeader("X-Organization-Id") Long organizationId,
            @Valid @RequestBody AllocationCreateRequest request) {
        AllocationResponse response = allocationService.createAllocation(organizationId, request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    @GetMapping("/{id}")
    @Operation(summary = "シフト予算割当の詳細を取得")
    public ApiResponse<AllocationResponse> getAllocation(
            @RequestHeader("X-Organization-Id") Long organizationId,
            @PathVariable("id") Long id) {
        AllocationResponse response = readFacade.get(organizationId, id);
        return ApiResponse.of(response);
    }

    @PutMapping("/{id}")
    @Operation(summary = "シフト予算割当を更新（楽観ロック）")
    public ApiResponse<AllocationResponse> updateAllocation(
            @RequestHeader("X-Organization-Id") Long organizationId,
            @PathVariable("id") Long id,
            @Valid @RequestBody AllocationUpdateRequest request) {
        AllocationResponse response = readFacade.update(organizationId, id, request);
        return ApiResponse.of(response);
    }

    @DeleteMapping("/{id}")
    @Operation(summary = "シフト予算割当を論理削除")
    public ResponseEntity<Void> deleteAllocation(
            @RequestHeader("X-Organization-Id") Long organizationId,
            @PathVariable("id") Long id) {
        readFacade.delete(organizationId, id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{id}/confirmed-consumptions")
    @Operation(summary = "割当の確定済み消化の一覧と解除可否を取得（BUDGET_ADMIN）")
    public ApiResponse<ConfirmedConsumptionListResponse> listConfirmedConsumptions(
            @RequestHeader("X-Organization-Id") Long organizationId,
            @PathVariable("id") Long id) {
        return ApiResponse.of(confirmedConsumptionService.list(organizationId, id));
    }

    @PostMapping("/{id}/confirmed-consumptions/release")
    @Operation(summary = "会計未計上の確定済み消化を解除（BUDGET_ADMIN・理由必須・監査ログ記録）")
    public ApiResponse<ConfirmedConsumptionReleaseResponse> releaseConfirmedConsumptions(
            @RequestHeader("X-Organization-Id") Long organizationId,
            @PathVariable("id") Long id,
            @Valid @RequestBody ConfirmedConsumptionReleaseRequest request) {
        return ApiResponse.of(confirmedConsumptionService.release(organizationId, id, request.reason()));
    }
}
