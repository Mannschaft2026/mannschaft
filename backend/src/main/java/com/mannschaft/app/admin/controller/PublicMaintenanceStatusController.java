package com.mannschaft.app.admin.controller;

import com.mannschaft.app.admin.dto.PublicMaintenanceStatusResponse;
import com.mannschaft.app.admin.service.PublicMaintenanceStatusService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.featuregate.AlwaysReachable;
import com.mannschaft.app.common.featuregate.AlwaysReachableCategory;
import com.mannschaft.app.common.security.IntentionallyPublic;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * メンテナンスの状態と予告の公開 API（F10.1）。
 *
 * <p><b>公開してよい理由</b>: 未ログインの画面（SSR を含む）が案内と予告を出すために読む。返すのは運営が利用者へ
 * 告知する内容だけで、予定の内部 ID・作成者・個人データ・テナント固有データを含まない。</p>
 */
@IntentionallyPublic("/api/v1/public/maintenance-status")
@RestController
@RequestMapping("/api/v1/public/maintenance-status")
@Tag(name = "メンテナンス状態（公開）", description = "未ログインでも読めるメンテナンスの状態と予告")
@RequiredArgsConstructor
public class PublicMaintenanceStatusController {

    private final PublicMaintenanceStatusService statusService;

    /** メンテナンスの状態と予告を取得する。 */
    @AlwaysReachable(category = AlwaysReachableCategory.GATE_CONTROL_PLANE,
            reason = "メンテナンス中の画面が状態を知り、案内の表示と復旧を行うため")
    @GetMapping
    @Operation(operationId = "getPublicMaintenanceStatus", summary = "メンテナンスの状態と予告の取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<PublicMaintenanceStatusResponse>> getStatus() {
        return ResponseEntity.ok().cacheControl(CacheControl.noCache()).body(ApiResponse.of(statusService.getStatus()));
    }
}
