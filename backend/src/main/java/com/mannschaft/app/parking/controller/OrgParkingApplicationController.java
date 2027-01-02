package com.mannschaft.app.parking.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.ErrorResponse;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.parking.ParkingScopeType;
import com.mannschaft.app.parking.dto.ApplicationResponse;
import com.mannschaft.app.parking.dto.CreateApplicationRequest;
import com.mannschaft.app.parking.dto.RejectApplicationRequest;
import com.mannschaft.app.parking.service.ParkingAccessGuard;
import com.mannschaft.app.parking.service.ParkingApplicationAccessPolicy;
import com.mannschaft.app.parking.service.ParkingApplicationService;
import com.mannschaft.app.parking.service.ParkingSpaceService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import com.mannschaft.app.common.SecurityUtils;

/**
 * 組織区画申請コントローラー（6 EP）。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/organizations/{organizationId}/parking/applications")
@Tag(name = "組織区画申請", description = "F09.3 組織区画申請管理")
@RequiredArgsConstructor
public class OrgParkingApplicationController {

    private final ParkingApplicationService applicationService;
    private final ParkingSpaceService spaceService;
    private final ParkingAccessGuard parkingAccessGuard;
    private final ParkingApplicationAccessPolicy accessPolicy;

    private static final String SCOPE_TYPE = ParkingScopeType.ORGANIZATION.name();

    @GetMapping
    @Operation(summary = "組織申請一覧")
    public ResponseEntity<PagedResponse<ApplicationResponse>> list(
            @PathVariable Long organizationId,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) int size) {
        Long userId = SecurityUtils.getCurrentUserId();
        parkingAccessGuard.requireScopeMember(SCOPE_TYPE, organizationId, userId);
        Page<ApplicationResponse> result = applicationService.list(SCOPE_TYPE, organizationId, userId,
                accessPolicy.canViewAll(SCOPE_TYPE, organizationId, userId), status,
                PageRequest.of(page, Math.min(size, 100), Sort.by(Sort.Direction.DESC, "createdAt")));
        PagedResponse.PageMeta meta = new PagedResponse.PageMeta(
                result.getTotalElements(), result.getNumber(), result.getSize(), result.getTotalPages());
        return ResponseEntity.ok(PagedResponse.of(result.getContent(), meta));
    }

    @PostMapping
    @Operation(summary = "組織区画申請")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201",
            description = "申請した", useReturnTypeSchema = true)
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
            description = "区画・受付状態・重複申請・車両割当または利用数上限の競合",
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = ErrorResponse.class)))
    public ResponseEntity<ApiResponse<ApplicationResponse>> create(
            @PathVariable Long organizationId,
            @Valid @RequestBody CreateApplicationRequest request) {
        Long actorId = SecurityUtils.getCurrentUserId();
        // SUPPORTER は申請不可（AC-15）。代理入力時の申請者は代理対象者（AC-14）
        Long applicantId = accessPolicy.resolveApplicant(SCOPE_TYPE, organizationId, actorId);
        parkingAccessGuard.requireOwnedVehicle(applicantId, request.getVehicleId());
        List<Long> spaceIds = spaceService.getSpaceIds(SCOPE_TYPE, organizationId);
        ApplicationResponse result = applicationService.create(spaceIds, applicantId, request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(result));
    }

    @PatchMapping("/{id}/approve")
    @Operation(summary = "組織申請承認")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
            description = "承認した", useReturnTypeSchema = true)
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
            description = "申請または区画の状態、車両割当または利用数上限の競合",
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = ErrorResponse.class)))
    public ResponseEntity<ApiResponse<ApplicationResponse>> approve(
            @PathVariable Long organizationId, @PathVariable Long id) {
        accessPolicy.requireManage(SCOPE_TYPE, organizationId, SecurityUtils.getCurrentUserId());
        ApplicationResponse result = applicationService.approve(SCOPE_TYPE, organizationId, id, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(result));
    }

    @PatchMapping("/{id}/reject")
    @Operation(summary = "組織申請拒否")
    public ResponseEntity<ApiResponse<ApplicationResponse>> reject(
            @PathVariable Long organizationId, @PathVariable Long id,
            @Valid @RequestBody RejectApplicationRequest request) {
        accessPolicy.requireManage(SCOPE_TYPE, organizationId, SecurityUtils.getCurrentUserId());
        ApplicationResponse result = applicationService.reject(SCOPE_TYPE, organizationId, id, request, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(result));
    }

    @DeleteMapping("/{id}")
    @Operation(summary = "組織申請取消")
    public ResponseEntity<Void> cancel(@PathVariable Long organizationId, @PathVariable Long id) {
        parkingAccessGuard.requireScopeMemberForWrite(SCOPE_TYPE, organizationId, SecurityUtils.getCurrentUserId());
        applicationService.cancel(SCOPE_TYPE, organizationId, id, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/lottery")
    @Operation(summary = "組織抽選実行")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200",
            description = "抽選を確定した", useReturnTypeSchema = true)
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
            description = "区画の状況・抽選受付・利用資格制約と競合",
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = ErrorResponse.class)))
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "422",
            description = "抽選候補が2件未満",
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = ErrorResponse.class)))
    public ResponseEntity<ApiResponse<List<ApplicationResponse>>> lottery(
            @PathVariable Long organizationId,
            @RequestParam Long spaceId) {
        accessPolicy.requireManage(SCOPE_TYPE, organizationId, SecurityUtils.getCurrentUserId());
        List<ApplicationResponse> result = applicationService.executeLottery(SCOPE_TYPE, organizationId, spaceId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(result));
    }
}
