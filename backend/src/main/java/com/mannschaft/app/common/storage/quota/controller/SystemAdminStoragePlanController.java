package com.mannschaft.app.common.storage.quota.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.AlwaysReachable;
import com.mannschaft.app.common.featuregate.AlwaysReachableCategory;
import com.mannschaft.app.common.security.AuthorizedByPathConfig;
import com.mannschaft.app.common.storage.quota.StoragePlanAdminService;
import com.mannschaft.app.common.storage.quota.StorageScopeType;
import com.mannschaft.app.common.storage.quota.StorageUsageSort;
import com.mannschaft.app.common.storage.quota.dto.StoragePlanAdminResponse;
import com.mannschaft.app.common.storage.quota.dto.SystemStorageUsageResponse;
import com.mannschaft.app.common.storage.quota.dto.UpdateStoragePlanRequest;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 運営（SYSTEM_ADMIN）向けのストレージプラン API（CMP-261224-1648）。
 *
 * <p>認可は {@code SecurityConfig} の {@code /api/v1/system-admin/**}。画面は先行リリースの範囲外で閉じるが、
 * API は運営用として開いたままにする（scope-out-routes.txt の裁可注記）。</p>
 */
@AuthorizedByPathConfig("/api/v1/system-admin/**")
@RestController
@RequestMapping("/api/v1/system-admin")
@Tag(name = "システム管理 - ストレージプラン")
@RequiredArgsConstructor
public class SystemAdminStoragePlanController {

    private final StoragePlanAdminService storagePlanAdminService;

    @GetMapping("/storage-plans")
    @AlwaysReachable(category = AlwaysReachableCategory.PLATFORM_INFRA, reason = "運営のストレージ容量の管理")
    @Operation(summary = "ストレージプラン一覧")
    public ResponseEntity<ApiResponse<List<StoragePlanAdminResponse>>> getPlans() {
        return ResponseEntity.ok(ApiResponse.of(storagePlanAdminService.getPlans()));
    }

    @PutMapping("/storage-plans/{id}")
    @AlwaysReachable(category = AlwaysReachableCategory.PLATFORM_INFRA, reason = "運営のストレージ容量の管理")
    @Operation(operationId = "updateSystemAdminStoragePlan", summary = "ストレージプランの名前と容量の変更")
    public ResponseEntity<ApiResponse<StoragePlanAdminResponse>> updatePlan(
            @PathVariable Long id, @Valid @RequestBody UpdateStoragePlanRequest request) {
        return ResponseEntity.ok(ApiResponse.of(
                storagePlanAdminService.updatePlan(id, request, SecurityUtils.getCurrentUserId())));
    }

    @GetMapping("/storage-usage")
    @AlwaysReachable(category = AlwaysReachableCategory.PLATFORM_INFRA, reason = "運営のストレージ容量の管理")
    @Operation(operationId = "getSystemAdminStorageUsage", summary = "全スコープのストレージ使用状況")
    public ResponseEntity<PagedResponse<SystemStorageUsageResponse>> getUsage(
            @RequestParam(required = false) StorageScopeType scopeType,
            @RequestParam(defaultValue = "false") boolean overOnly,
            @RequestParam(defaultValue = "USAGE_RATE") StorageUsageSort sort,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Page<SystemStorageUsageResponse> result =
                storagePlanAdminService.getUsage(scopeType, overOnly, sort, page, size);
        return ResponseEntity.ok(PagedResponse.of(result.getContent(), new PagedResponse.PageMeta(
                result.getTotalElements(), result.getNumber(), result.getSize(), result.getTotalPages())));
    }
}
