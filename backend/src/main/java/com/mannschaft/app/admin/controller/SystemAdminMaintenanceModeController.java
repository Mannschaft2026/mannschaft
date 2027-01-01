package com.mannschaft.app.admin.controller;

import com.mannschaft.app.admin.SystemOperationMode;
import com.mannschaft.app.admin.dto.MaintenanceModeResponse;
import com.mannschaft.app.admin.dto.UpdateMaintenanceModeRequest;
import com.mannschaft.app.admin.service.MaintenanceModeSwitchService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.AlwaysReachable;
import com.mannschaft.app.common.featuregate.AlwaysReachableCategory;
import com.mannschaft.app.common.security.AuthorizedByPathConfig;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 稼働モードの参照と即時切替（F10.1・SYSTEM_ADMIN 限定）。
 *
 * <p><b>認可根拠</b>: SecurityConfig の requestMatchers("/api/v1/system-admin/**").hasRole("SYSTEM_ADMIN")</p>
 */
@AuthorizedByPathConfig("/api/v1/system-admin/**")
@RestController
@RequestMapping("/api/v1/system-admin/maintenance-mode")
@Tag(name = "システム管理 - 稼働モード", description = "F10.1 メンテナンスモードの参照と即時切替API")
@RequiredArgsConstructor
public class SystemAdminMaintenanceModeController {

    private final MaintenanceModeSwitchService switchService;

    /** 現在の稼働モードを取得する。 */
    @AlwaysReachable(category = AlwaysReachableCategory.GATE_CONTROL_PLANE,
            reason = "メンテナンス中でも運営者が現在の稼働モードを確かめるため")
    @GetMapping
    @Operation(summary = "稼働モード取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<MaintenanceModeResponse>> getMode() {
        return ResponseEntity.ok(ApiResponse.of(switchService.getState()));
    }

    /** 稼働モードを即時に切り替える。 */
    @AlwaysReachable(category = AlwaysReachableCategory.GATE_CONTROL_PLANE,
            reason = "メンテナンス中でも運営者が通常稼働へ戻せるようにするため")
    @PutMapping
    @Operation(summary = "稼働モード即時切替")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "切替成功")
    public ResponseEntity<ApiResponse<MaintenanceModeResponse>> updateMode(
            @Valid @RequestBody UpdateMaintenanceModeRequest request) {
        return ResponseEntity.ok(ApiResponse.of(switchService.switchMode(
                EnumInputParser.parse(SystemOperationMode.class, request.getMode(), "mode"), request.getMessage(),
                SecurityUtils.getCurrentUserId())));
    }
}
