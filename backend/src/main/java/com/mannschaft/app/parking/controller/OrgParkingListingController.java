package com.mannschaft.app.parking.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.parking.ParkingScopeType;
import com.mannschaft.app.parking.dto.*;
import com.mannschaft.app.parking.service.ParkingAccessGuard;
import com.mannschaft.app.parking.service.ParkingApplicationAccessPolicy;
import com.mannschaft.app.parking.service.ParkingListingService;
import com.mannschaft.app.parking.service.ParkingSpaceService;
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
 * 組織譲渡希望コントローラー（7 EP）。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/organizations/{organizationId}/parking/listings")
@Tag(name = "組織譲渡希望", description = "F09.3 組織譲渡希望管理")
@RequiredArgsConstructor
public class OrgParkingListingController {

    private final ParkingListingService listingService;
    private final ParkingSpaceService spaceService;
    private final ParkingAccessGuard parkingAccessGuard;
    private final ParkingApplicationAccessPolicy accessPolicy;

    private static final String SCOPE_TYPE = ParkingScopeType.ORGANIZATION.name();

    @GetMapping
    @Operation(summary = "組織譲渡希望一覧")
    public ResponseEntity<PagedResponse<ListingResponse>> list(
            @PathVariable Long organizationId,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        parkingAccessGuard.requireScopeMember(SCOPE_TYPE, organizationId, SecurityUtils.getCurrentUserId());
        List<Long> spaceIds = spaceService.getSpaceIds(SCOPE_TYPE, organizationId);
        Page<ListingResponse> result = listingService.list(spaceIds, status,
                PageRequest.of(page, Math.min(size, 100), Sort.by(Sort.Direction.DESC, "createdAt")));
        PagedResponse.PageMeta meta = new PagedResponse.PageMeta(
                result.getTotalElements(), result.getNumber(), result.getSize(), result.getTotalPages());
        return ResponseEntity.ok(PagedResponse.of(result.getContent(), meta));
    }

    @PostMapping
    @Operation(summary = "組織譲渡希望作成")
    public ResponseEntity<ApiResponse<ListingResponse>> create(
            @PathVariable Long organizationId,
            @Valid @RequestBody CreateListingRequest request) {
        parkingAccessGuard.requireScopeMemberForWrite(SCOPE_TYPE, organizationId, SecurityUtils.getCurrentUserId());
        List<Long> spaceIds = spaceService.getSpaceIds(SCOPE_TYPE, organizationId);
        ListingResponse result = listingService.create(spaceIds, SecurityUtils.getCurrentUserId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(result));
    }

    @GetMapping("/{id}")
    @Operation(summary = "組織譲渡希望詳細")
    public ResponseEntity<ApiResponse<ListingDetailResponse>> getDetail(
            @PathVariable Long organizationId, @PathVariable Long id) {
        parkingAccessGuard.requireScopeMember(SCOPE_TYPE, organizationId, SecurityUtils.getCurrentUserId());
        List<Long> spaceIds = spaceService.getSpaceIds(SCOPE_TYPE, organizationId);
        ListingDetailResponse result = listingService.getDetail(spaceIds, id);
        return ResponseEntity.ok(ApiResponse.of(result));
    }

    @PutMapping("/{id}")
    @Operation(summary = "組織譲渡希望更新")
    public ResponseEntity<ApiResponse<ListingResponse>> update(
            @PathVariable Long organizationId, @PathVariable Long id,
            @Valid @RequestBody UpdateListingRequest request) {
        parkingAccessGuard.requireScopeMemberForWrite(SCOPE_TYPE, organizationId, SecurityUtils.getCurrentUserId());
        List<Long> spaceIds = spaceService.getSpaceIds(SCOPE_TYPE, organizationId);
        ListingResponse result = listingService.update(spaceIds, id, request, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(result));
    }

    @DeleteMapping("/{id}")
    @Operation(summary = "組織譲渡希望削除")
    public ResponseEntity<Void> delete(@PathVariable Long organizationId, @PathVariable Long id) {
        parkingAccessGuard.requireScopeMemberForWrite(SCOPE_TYPE, organizationId, SecurityUtils.getCurrentUserId());
        List<Long> spaceIds = spaceService.getSpaceIds(SCOPE_TYPE, organizationId);
        listingService.delete(spaceIds, id, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{id}/apply")
    @Operation(summary = "組織譲渡希望申込")
    public ResponseEntity<ApiResponse<ApplicationResponse>> apply(
            @PathVariable Long organizationId, @PathVariable Long id,
            @Valid @RequestBody ListingApplyRequest request) {
        Long applicantId = accessPolicy.resolveApplicant(SCOPE_TYPE, organizationId, SecurityUtils.getCurrentUserId());
        parkingAccessGuard.requireOwnedVehicle(applicantId, request.getVehicleId());
        List<Long> spaceIds = spaceService.getSpaceIds(SCOPE_TYPE, organizationId);
        ApplicationResponse result = listingService.apply(spaceIds, id, applicantId, request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(result));
    }

    @PatchMapping("/{id}/transfer")
    @Operation(summary = "組織譲渡確定")
    public ResponseEntity<ApiResponse<ListingDetailResponse>> transfer(
            @PathVariable Long organizationId, @PathVariable Long id) {
        parkingAccessGuard.requireScopeAdmin(SCOPE_TYPE, organizationId, SecurityUtils.getCurrentUserId());
        List<Long> spaceIds = spaceService.getSpaceIds(SCOPE_TYPE, organizationId);
        ListingDetailResponse result = listingService.transfer(spaceIds, id);
        return ResponseEntity.ok(ApiResponse.of(result));
    }
}
