package com.mannschaft.app.shift.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.shift.dto.ShiftBreakWarningResponse;
import com.mannschaft.app.shift.service.ShiftBreakWarningFacade;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 労働基準法34条の休憩不足の警告 API（CMP-260909-2155・設計 F03.5 §11.3.6）。
 *
 * <p>休憩は同じメンバーの同じ勤務日の割当枠どうしの隙間として表現される。実労働が6時間を超えて休憩45分未満、
 * または8時間を超えて60分未満の（メンバー, 勤務日）を返す。<b>警告であり、保存・公開は止めない</b>
 * （マスター判断 2026-12-04）。判定は BE に置き、Web とネイティブアプリで同じ結果を使う。</p>
 *
 * <p><b>認可:</b> scope は<b>パス変数でなくスケジュール実体由来</b>（{@code scheduleId} から解決した teamId）のため
 * 宣言は {@code isAuthenticated()} に留め、真の per-scope 認可は {@link ShiftBreakWarningFacade}
 * （トランザクションの外。管理者の形の閲覧に限る）で強制する。</p>
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/shifts")
@Tag(name = "シフト枠管理", description = "F03.5 シフト枠のCRUD・一括操作")
@RequiredArgsConstructor
public class ShiftBreakWarningController {

    private final ShiftBreakWarningFacade breakWarningFacade;

    /**
     * シフト表の休憩不足の警告を、勤務日昇順 → メンバー ID 昇順で返す（不足が無ければ空配列）。
     */
    @GetMapping("/schedules/{scheduleId}/break-warnings")
    @Operation(summary = "休憩不足の警告一覧（労働基準法34条。警告のみで保存・公開は止めない）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功（不足が無ければ空配列）")
    @PreAuthorize("isAuthenticated()")
    @RequireFeature("FEATURE_SHIFT_ENABLED")
    public ResponseEntity<ApiResponse<List<ShiftBreakWarningResponse>>> listBreakWarnings(
            @PathVariable Long scheduleId) {
        List<ShiftBreakWarningResponse> responses =
                breakWarningFacade.listBreakWarnings(scheduleId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(responses));
    }
}
