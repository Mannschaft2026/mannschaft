package com.mannschaft.app.activity.controller;

import com.mannschaft.app.supportaccess.web.SupportAccessDenied;
import com.mannschaft.app.activity.ActivityScopeType;
import com.mannschaft.app.activity.dto.ActivityFieldStatsResponse;
import com.mannschaft.app.activity.dto.ActivityStatsResponse;
import com.mannschaft.app.activity.service.ActivityStatsService;
import com.mannschaft.app.activity.service.ActivityScopeAccessGuard;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import jakarta.servlet.http.HttpServletResponse;
import java.time.LocalDate;

/**
 * 活動記録統計・エクスポートコントローラー。
 */
@RestController
@RequestMapping("/api/v1/activities")
@Tag(name = "活動統計", description = "F06.4 活動統計・集計・エクスポート")
@RequiredArgsConstructor
public class ActivityStatsController {

    private final ActivityStatsService statsService;
    private final ActivityScopeAccessGuard scopeAccessGuard;
    private final com.mannschaft.app.activity.service.AutomaticActivityListService automaticAccess;

    /**
     * 統計・エクスポートAPIの認可ゲート。対象スコープの中身を読める会員のみ実行可（非会員・非公開チームの
     * MEMBER 未満は部外者と同一の 403 = COMMON_002。CMP-261124-0159 F00 §20.3）。
     *
     * <p>パラメータ validation 後・サービス委譲前に先行で呼ぶ。判定はスコープ種別を網羅的に
     * ディスパッチする {@link ActivityScopeAccessGuard} に委譲する。</p>
     */
    private void checkScopeContentAccess(ActivityScopeType scopeType, Long scopeId) {
        scopeAccessGuard.checkScopeContentAccess(SecurityUtils.getCurrentUserId(), scopeType, scopeId);
    }

    /**
     * 活動統計を取得する。
     */
    @GetMapping("/stats")
    @Operation(summary = "活動統計")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<ActivityStatsResponse>> getStats(
            @RequestParam("scope_type") String scopeType,
            @RequestParam("scope_id") Long scopeId,
            @RequestParam(value = "template_id", required = false) Long templateId,
            @RequestParam(value = "period", defaultValue = "MONTH") String period,
            @RequestParam(value = "date_from", required = false) LocalDate dateFrom,
            @RequestParam(value = "date_to", required = false) LocalDate dateTo) {
        ActivityScopeType scope = ActivityScopeType.valueOf(scopeType);
        checkScopeContentAccess(scope, scopeId);
        ActivityStatsResponse response = statsService.getStatsWithAutomaticAccess(
                scope, scopeId, templateId, period, dateFrom, dateTo,
                automaticAccess.actualIds(SecurityUtils.getCurrentUserId(), scope, scopeId));
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * カスタムフィールドの集計データを取得する（F06.4 §15.4）。認可は {@code /stats} と同じ MEMBER 以上で、公開チームの
     * サポーター・ゲスト・部外者・他テナントは部外者と同一の 403（COMMON_002）。
     */
    @GetMapping("/stats/fields")
    @Operation(summary = "フィールド集計")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<ActivityFieldStatsResponse>> getFieldStats(
            @RequestParam("scope_type") String scopeType,
            @RequestParam("scope_id") Long scopeId,
            @RequestParam("template_id") Long templateId,
            @RequestParam("field_key") String fieldKey,
            @RequestParam(value = "period", defaultValue = "MONTH") String period) {
        ActivityScopeType scope = ActivityScopeType.valueOf(scopeType);
        scopeAccessGuard.checkRegularMemberOrAbove(SecurityUtils.getCurrentUserId(), scope, scopeId);
        ActivityFieldStatsResponse response = statsService.getFieldStats(
                scope, scopeId, templateId, fieldKey, period);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 活動記録をCSVエクスポートする。
     */
    @SupportAccessDenied
    @GetMapping("/export")
    @Operation(summary = "CSVエクスポート")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "エクスポート成功")
    public void exportCsv(
            @RequestParam("scope_type") String scopeType,
            @RequestParam("scope_id") Long scopeId,
            @RequestParam(value = "template_id", required = false) Long templateId,
            @RequestParam(value = "date_from", required = false) LocalDate dateFrom,
            @RequestParam(value = "date_to", required = false) LocalDate dateTo,
            HttpServletResponse response) {
        ActivityScopeType scope = ActivityScopeType.valueOf(scopeType);
        checkScopeContentAccess(scope, scopeId);
        Long userId = SecurityUtils.getCurrentUserId();
        // CMP-261124-0159 F06.4 §15.5: CSV 出力は管理者（ADMIN / DEPUTY_ADMIN）だけ。MEMBER 以下は 403 COMMON_002
        scopeAccessGuard.checkAdminOrAbove(userId, scope, scopeId);
        // CMP-261124-0158: manual 行も認証済み一覧と同じ可視レベルで絞る（SUPPORTER に MEMBERS_ONLY を書き出さない）
        var levels = automaticAccess.readLevels(userId, scope, scopeId);
        statsService.exportCsvWithAutomaticAccess(
                scope, scopeId, templateId, dateFrom, dateTo, response,
                automaticAccess.actualIds(userId, scope, scopeId),
                levels.visibilities(), userId, levels.systemAdmin());
    }
}
