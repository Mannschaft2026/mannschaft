package com.mannschaft.app.performance.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.performance.dto.CreateMetricRequest;
import com.mannschaft.app.performance.dto.FromTemplateRequest;
import com.mannschaft.app.performance.dto.FromTemplateResponse;
import com.mannschaft.app.performance.dto.LinkableFieldResponse;
import com.mannschaft.app.performance.dto.MetricResponse;
import com.mannschaft.app.performance.dto.SortOrderRequest;
import com.mannschaft.app.performance.dto.SortOrderResponse;
import com.mannschaft.app.performance.dto.UpdateMetricRequest;
import com.mannschaft.app.performance.service.PerformanceMetricService;
import com.mannschaft.app.performance.service.PerformanceMetricViewScope;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import com.mannschaft.app.common.SecurityUtils;

/**
 * パフォーマンス指標コントローラー。指標定義のCRUD・テンプレート・並び順管理APIを提供する。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/teams/{teamId}/performance/metrics")
@Tag(name = "パフォーマンス指標", description = "F07.2 パフォーマンス指標定義CRUD・テンプレート・並び順管理")
@RequiredArgsConstructor
public class PerformanceMetricController {

    private final PerformanceMetricService metricService;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /** F00.5 メンバーシップ・ロール判定のスコープ種別（チーム）。 */
    private static final String SCOPE_TEAM = "TEAM";

    /**
     * 指標定義一覧を取得する。
     */
    @GetMapping
    @Operation(summary = "指標定義一覧取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<MetricResponse>>> listMetrics(
            @PathVariable Long teamId) {
        // 読み取りの共通の門（親チーム上限を含む。F00 §20.5.1）。PerformanceMetricService はコンストラクタ署名が凍結ストア
        // （D-5）の照合キーに載っていて門を注入できないため、唯一の呼び出し元であるここで門を通す。
        Long actorUserId = SecurityUtils.getCurrentUserId();
        scopeContentAccessGate.checkRegularMemberContentAccess(actorUserId, teamId, SCOPE_TEAM);
        List<MetricResponse> metrics = metricService.listMetrics(
                teamId, PerformanceMetricViewScope.resolve(scopeContentAccessGate, actorUserId, teamId));
        return ResponseEntity.ok(ApiResponse.of(metrics));
    }

    /**
     * 指標定義を作成する。
     */
    @PostMapping
    @Operation(summary = "指標定義作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<MetricResponse>> createMetric(
            @PathVariable Long teamId,
            @Valid @RequestBody CreateMetricRequest request) {
        rejectBeyondCap(teamId);
        MetricResponse response = metricService.createMetric(teamId, SecurityUtils.getCurrentUserId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * 指標定義を更新する。
     */
    @PutMapping("/{id}")
    @Operation(summary = "指標定義更新")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<MetricResponse>> updateMetric(
            @PathVariable Long teamId,
            @PathVariable Long id,
            @Valid @RequestBody UpdateMetricRequest request) {
        rejectBeyondCapAsNotFound(teamId);
        MetricResponse response = metricService.updateMetric(teamId, id, SecurityUtils.getCurrentUserId(), request);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 指標定義を無効化する（is_active = false）。
     */
    @DeleteMapping("/{id}")
    @Operation(summary = "指標定義無効化")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "無効化成功")
    public ResponseEntity<Void> deactivateMetric(
            @PathVariable Long teamId,
            @PathVariable Long id) {
        rejectBeyondCapAsNotFound(teamId);
        metricService.deactivateMetric(teamId, id, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }

    /**
     * テンプレートから指標を一括作成する。
     */
    @PostMapping("/from-template")
    @Operation(summary = "テンプレートから指標一括作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<FromTemplateResponse>> createFromTemplate(
            @PathVariable Long teamId,
            @Valid @RequestBody FromTemplateRequest request) {
        rejectBeyondCap(teamId);
        FromTemplateResponse response = metricService.createFromTemplate(teamId, SecurityUtils.getCurrentUserId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * 指標の並び順を一括更新する。
     */
    @PatchMapping("/sort-order")
    @Operation(summary = "指標並び順一括更新")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<SortOrderResponse>> updateSortOrder(
            @PathVariable Long teamId,
            @Valid @RequestBody SortOrderRequest request) {
        rejectBeyondCap(teamId);
        SortOrderResponse response = metricService.updateSortOrder(teamId, SecurityUtils.getCurrentUserId(), request);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 活動記録連携可能なカスタムフィールド一覧を取得する。
     */
    @GetMapping("/linkable-fields")
    @Operation(summary = "活動記録連携可能フィールド一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<LinkableFieldResponse>>> listLinkableFields(
            @PathVariable Long teamId) {
        // 読み取りの共通の門（親チーム上限を含む）。listMetrics と同じ理由でコントローラーで通す。
        scopeContentAccessGate.checkRegularMemberContentAccess(SecurityUtils.getCurrentUserId(), teamId, SCOPE_TEAM);
        List<LinkableFieldResponse> fields = metricService.listLinkableFields(teamId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(fields));
    }

    /**
     * 指標を検索する更新・無効化では、上限による拒否を「対象の指標が無い」応答（404 METRIC_NOT_FOUND）に揃える
     * （従来は不在なら 404。非公開チームだけ 403 にすると、応答の差でそのチームの存在が判別できてしまう）。
     */
    private void rejectBeyondCapAsNotFound(Long teamId) {
        if (scopeContentAccessGate.isBeyondTeamContentCapUnlessSystemAdmin(SecurityUtils.getCurrentUserId(), teamId, SCOPE_TEAM)) {
            throw new BusinessException(com.mannschaft.app.performance.PerformanceErrorCode.METRIC_NOT_FOUND);
        }
    }

    /**
     * 管理者専用の書き込み（応答に指標の中身を返す）にも親チーム上限を AND する。管理者ロールの確認は各サービスが行い、
     * 在籍を失ってロールだけ残った人が非公開チームで通らないよう、ここで上限を先に確かめる
     * （PerformanceMetricService はコンストラクタ署名が凍結ストアの照合キーのため門を注入できない）。
     * 拒否は管理者権限なしと同一の 403 COMMON_002。
     */
    private void rejectBeyondCap(Long teamId) {
        if (scopeContentAccessGate.isBeyondTeamContentCapUnlessSystemAdmin(SecurityUtils.getCurrentUserId(), teamId, SCOPE_TEAM)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }
}
