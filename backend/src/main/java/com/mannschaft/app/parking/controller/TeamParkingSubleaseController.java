package com.mannschaft.app.parking.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.parking.ParkingScopeType;
import com.mannschaft.app.parking.dto.*;
import com.mannschaft.app.parking.service.ParkingAccessGuard;
import com.mannschaft.app.parking.service.ParkingApplicationAccessPolicy;
import com.mannschaft.app.parking.service.ParkingSpaceService;
import com.mannschaft.app.parking.service.ParkingSubleasePaymentAccessPolicy;
import com.mannschaft.app.parking.service.ParkingSubleaseService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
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
 * チームサブリースコントローラー（10 EP）。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/teams/{teamId}/parking/subleases")
@Tag(name = "チームサブリース", description = "F09.3 チームサブリース管理")
@RequiredArgsConstructor
public class TeamParkingSubleaseController {

    private final ParkingSubleaseService subleaseService;
    private final ParkingSpaceService spaceService;
    private final ParkingAccessGuard parkingAccessGuard;
    private final ParkingSubleasePaymentAccessPolicy subleasePaymentAccessPolicy;
    private final ParkingApplicationAccessPolicy accessPolicy;

    private static final String SCOPE_TYPE = ParkingScopeType.TEAM.name();

    @GetMapping
    @Operation(summary = "チームサブリース一覧")
    public ResponseEntity<PagedResponse<SubleaseResponse>> list(
            @PathVariable Long teamId,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        parkingAccessGuard.requireScopeMember(SCOPE_TYPE, teamId, SecurityUtils.getCurrentUserId());
        List<Long> spaceIds = spaceService.getSpaceIds(SCOPE_TYPE, teamId);
        Page<SubleaseResponse> result = subleaseService.list(spaceIds, status,
                PageRequest.of(page, Math.min(size, 100), Sort.by(Sort.Direction.DESC, "createdAt")));
        PagedResponse.PageMeta meta = new PagedResponse.PageMeta(
                result.getTotalElements(), result.getNumber(), result.getSize(), result.getTotalPages());
        return ResponseEntity.ok(PagedResponse.of(result.getContent(), meta));
    }

    @PostMapping
    @Operation(summary = "チームサブリース作成")
    public ResponseEntity<ApiResponse<SubleaseResponse>> create(
            @PathVariable Long teamId,
            @Valid @RequestBody CreateSubleaseRequest request) {
        parkingAccessGuard.requireScopeMemberForWrite(SCOPE_TYPE, teamId, SecurityUtils.getCurrentUserId());
        List<Long> spaceIds = spaceService.getSpaceIds(SCOPE_TYPE, teamId);
        SubleaseResponse result = subleaseService.create(spaceIds, SecurityUtils.getCurrentUserId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(result));
    }

    @GetMapping("/{id}")
    @Operation(summary = "チームサブリース詳細")
    public ResponseEntity<ApiResponse<SubleaseDetailResponse>> getDetail(
            @PathVariable Long teamId, @PathVariable Long id) {
        parkingAccessGuard.requireScopeMember(SCOPE_TYPE, teamId, SecurityUtils.getCurrentUserId());
        List<Long> spaceIds = spaceService.getSpaceIds(SCOPE_TYPE, teamId);
        SubleaseDetailResponse result = subleaseService.getDetail(spaceIds, id);
        return ResponseEntity.ok(ApiResponse.of(result));
    }

    @PutMapping("/{id}")
    @Operation(summary = "チームサブリース更新")
    public ResponseEntity<ApiResponse<SubleaseResponse>> update(
            @PathVariable Long teamId, @PathVariable Long id,
            @Valid @RequestBody UpdateSubleaseRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        parkingAccessGuard.requireScopeMemberForWrite(SCOPE_TYPE, teamId, userId);
        // 管理者（ADMIN / MANAGE_PARKING 保有者）または提供者本人（CMP-261209-0503。管理者の判定は D-3T 回避のため入口、
        // 提供者本人かは Service が判定する）
        boolean canManage = accessPolicy.canManage(SCOPE_TYPE, teamId, userId);
        List<Long> spaceIds = spaceService.getSpaceIds(SCOPE_TYPE, teamId);
        SubleaseResponse result = subleaseService.update(spaceIds, id, request, userId, canManage);
        return ResponseEntity.ok(ApiResponse.of(result));
    }

    @DeleteMapping("/{id}")
    @Operation(summary = "チームサブリース削除")
    public ResponseEntity<Void> delete(@PathVariable Long teamId, @PathVariable Long id) {
        Long userId = SecurityUtils.getCurrentUserId();
        parkingAccessGuard.requireScopeMemberForWrite(SCOPE_TYPE, teamId, userId);
        // 管理者（ADMIN / MANAGE_PARKING 保有者）または提供者本人（CMP-261209-0503。管理者の判定は D-3T 回避のため入口、
        // 提供者本人かは Service が判定する）
        boolean canManage = accessPolicy.canManage(SCOPE_TYPE, teamId, userId);
        List<Long> spaceIds = spaceService.getSpaceIds(SCOPE_TYPE, teamId);
        subleaseService.delete(spaceIds, id, userId, canManage);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{id}/apply")
    @Operation(summary = "チームサブリース申込")
    public ResponseEntity<ApiResponse<SubleaseApplicationResponse>> apply(
            @PathVariable Long teamId, @PathVariable Long id,
            @Valid @RequestBody ApplySubleaseRequest request) {
        parkingAccessGuard.requireScopeMemberForWrite(SCOPE_TYPE, teamId, SecurityUtils.getCurrentUserId());
        // 申込に使う車両は申込者本人のもの（他人・存在しない・削除済みは 404 PARKING_002 で区別しない。CMP-261124-2329）
        parkingAccessGuard.requireOwnedVehicle(SecurityUtils.getCurrentUserId(), request.getVehicleId());
        List<Long> spaceIds = spaceService.getSpaceIds(SCOPE_TYPE, teamId);
        SubleaseApplicationResponse result = subleaseService.apply(spaceIds, id, SecurityUtils.getCurrentUserId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(result));
    }

    @PatchMapping("/{id}/approve")
    @Operation(summary = "チームサブリース承認")
    public ResponseEntity<ApiResponse<SubleaseDetailResponse>> approve(
            @PathVariable Long teamId, @PathVariable Long id,
            @Valid @RequestBody ApproveSubleaseRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        parkingAccessGuard.requireScopeMemberForWrite(SCOPE_TYPE, teamId, userId);
        // 操作は ADMIN / MANAGE_PARKING 保有者のみ（F09.3 §2。CMP-261209-0503。判定は D-3T 回避のため入口）
        boolean canManage = accessPolicy.canManage(SCOPE_TYPE, teamId, userId);
        List<Long> spaceIds = spaceService.getSpaceIds(SCOPE_TYPE, teamId);
        SubleaseDetailResponse result = subleaseService.approve(spaceIds, id, request, canManage);
        return ResponseEntity.ok(ApiResponse.of(result));
    }

    @PatchMapping("/{id}/terminate")
    @Operation(summary = "チームサブリース終了")
    public ResponseEntity<ApiResponse<SubleaseDetailResponse>> terminate(
            @PathVariable Long teamId, @PathVariable Long id) {
        Long userId = SecurityUtils.getCurrentUserId();
        parkingAccessGuard.requireScopeMemberForWrite(SCOPE_TYPE, teamId, userId);
        // 管理者（ADMIN / MANAGE_PARKING 保有者）または提供者本人（CMP-261209-0503。管理者の判定は D-3T 回避のため入口、
        // 提供者本人かは Service が判定する）
        boolean canManage = accessPolicy.canManage(SCOPE_TYPE, teamId, userId);
        List<Long> spaceIds = spaceService.getSpaceIds(SCOPE_TYPE, teamId);
        SubleaseDetailResponse result = subleaseService.terminate(spaceIds, id, userId, canManage);
        return ResponseEntity.ok(ApiResponse.of(result));
    }

    @GetMapping("/{id}/payments")
    @Operation(summary = "チームサブリース決済一覧")
    public ResponseEntity<PagedResponse<SubleasePaymentResponse>> getPayments(
            @PathVariable Long teamId, @PathVariable Long id,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Long userId = SecurityUtils.getCurrentUserId();
        parkingAccessGuard.requireScopeMember(SCOPE_TYPE, teamId, userId);
        // CMP-261202-0040: 決済明細は提供者・借り手・ADMIN・MANAGE_PARKING を持つ DEPUTY_ADMIN のみ（当事者照合は Service）。管理者判定は tx の外で行う。
        boolean scopeManager = subleasePaymentAccessPolicy.canViewAsManager(SCOPE_TYPE, teamId, userId);
        List<Long> spaceIds = spaceService.getSpaceIds(SCOPE_TYPE, teamId);
        Page<SubleasePaymentResponse> result = subleaseService.getPayments(spaceIds, id, userId, scopeManager,
                PageRequest.of(page, Math.min(size, 100), Sort.by(Sort.Direction.DESC, "createdAt")));
        PagedResponse.PageMeta meta = new PagedResponse.PageMeta(
                result.getTotalElements(), result.getNumber(), result.getSize(), result.getTotalPages());
        return ResponseEntity.ok(PagedResponse.of(result.getContent(), meta));
    }
}
