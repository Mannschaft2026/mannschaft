package com.mannschaft.app.parking.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.parking.ParkingScopeType;
import com.mannschaft.app.parking.dto.CreateWatchlistRequest;
import com.mannschaft.app.parking.dto.WatchlistResponse;
import com.mannschaft.app.parking.service.ParkingAccessGuard;
import com.mannschaft.app.parking.service.ParkingWatchlistService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import com.mannschaft.app.common.SecurityUtils;

/**
 * チームウォッチリストコントローラー（3 EP）。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/teams/{teamId}/parking/watchlist")
@Tag(name = "チームウォッチリスト", description = "F09.3 チーム駐車場ウォッチリスト")
@RequiredArgsConstructor
public class TeamParkingWatchlistController {

    private final ParkingWatchlistService watchlistService;
    private final ParkingAccessGuard parkingAccessGuard;

    private static final String SCOPE_TYPE = ParkingScopeType.TEAM.name();

    @GetMapping
    @Operation(summary = "チームウォッチリスト一覧")
    public ResponseEntity<ApiResponse<List<WatchlistResponse>>> list(@PathVariable Long teamId) {
        parkingAccessGuard.requireScopeMember(SCOPE_TYPE, teamId, SecurityUtils.getCurrentUserId());
        List<WatchlistResponse> result = watchlistService.list(SecurityUtils.getCurrentUserId(), SCOPE_TYPE, teamId);
        return ResponseEntity.ok(ApiResponse.of(result));
    }

    @PostMapping
    @Operation(summary = "チームウォッチリスト追加")
    public ResponseEntity<ApiResponse<WatchlistResponse>> create(
            @PathVariable Long teamId,
            @Valid @RequestBody CreateWatchlistRequest request) {
        parkingAccessGuard.requireScopeMemberForWrite(SCOPE_TYPE, teamId, SecurityUtils.getCurrentUserId());
        WatchlistResponse result = watchlistService.create(SecurityUtils.getCurrentUserId(), SCOPE_TYPE, teamId, request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(result));
    }

    @DeleteMapping("/{id}")
    @Operation(summary = "チームウォッチリスト削除")
    public ResponseEntity<Void> delete(@PathVariable Long teamId, @PathVariable Long id) {
        parkingAccessGuard.requireScopeMemberForWrite(SCOPE_TYPE, teamId, SecurityUtils.getCurrentUserId());
        watchlistService.delete(SecurityUtils.getCurrentUserId(), SCOPE_TYPE, teamId, id);
        return ResponseEntity.noContent().build();
    }
}
