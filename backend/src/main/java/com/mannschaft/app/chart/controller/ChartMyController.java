package com.mannschaft.app.chart.controller;

import com.mannschaft.app.common.paging.PageRequests;
import com.mannschaft.app.chart.dto.ChartRecordSummaryResponse;
import com.mannschaft.app.chart.dto.MyChartDetailResponse;
import com.mannschaft.app.chart.service.ChartMyFacade;
import com.mannschaft.app.chart.service.ChartRecordService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.security.SelfScopedEndpoint;

/**
 * マイカルテコントローラー。自分に共有されたカルテを全チーム横断で取得する。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/charts")
@Tag(name = "マイカルテ", description = "F07.4 自分のカルテ（共有されたもの）")
@RequiredArgsConstructor
public class ChartMyController {

    private final ChartRecordService chartRecordService;
    private final ChartMyFacade chartMyFacade;

    /**
     * 19. 自分のカルテ（共有されたもの）
     * GET /api/v1/charts/me
     */
    @SelfScopedEndpoint("ChartRecordService#listMyCharts は customerUserId= "
        + "SecurityUtils.getCurrentUserId() で絞り込み、teamId は任意の絞り込み条件にすぎない")
    @GetMapping("/me")
    @Operation(summary = "マイカルテ一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<PagedResponse<ChartRecordSummaryResponse>> listMyCharts(
            @RequestParam(required = false) Long teamId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Page<ChartRecordSummaryResponse> result = chartRecordService.listMyCharts(
                SecurityUtils.getCurrentUserId(), teamId, PageRequests.of(page, size));
        PagedResponse.PageMeta meta = new PagedResponse.PageMeta(
                result.getTotalElements(), result.getNumber(), result.getSize(), result.getTotalPages());
        return ResponseEntity.ok(PagedResponse.of(result.getContent(), meta));
    }

    /**
     * 19-2. 自分のカルテ詳細（共有されたもの。CMP-261205-2113）
     * GET /api/v1/charts/me/{id}
     *
     * <p>顧客本人かつ共有済みのカルテだけを返す。チームの在籍は問わない（一覧と同じ）。それ以外（未共有・他人・
     * 存在しない・削除済み）はすべて 404 CHART_001（有無を漏らさない）。写真は共有済みのものだけを返す。</p>
     */
    @SelfScopedEndpoint("ChartMyFacade#getMyChart は customerUserId = SecurityUtils.getCurrentUserId() かつ "
        + "is_shared_to_customer = true でカルテを引き、id は絞り込み条件にすぎない（他人のカルテは 404）")
    @GetMapping("/me/{id}")
    @Operation(summary = "マイカルテ詳細")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "本人に共有されたカルテが無い")
    public ResponseEntity<ApiResponse<MyChartDetailResponse>> getMyChart(@PathVariable Long id) {
        return ResponseEntity.ok(ApiResponse.of(chartMyFacade.getMyChart(SecurityUtils.getCurrentUserId(), id)));
    }
}
