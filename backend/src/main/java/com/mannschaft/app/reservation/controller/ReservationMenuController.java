package com.mannschaft.app.reservation.controller;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.reservation.dto.CreateReservationMenuRequest;
import com.mannschaft.app.reservation.dto.ReservationMenuDeleteResponse;
import com.mannschaft.app.reservation.dto.ReservationMenuResponse;
import com.mannschaft.app.reservation.dto.UpdateReservationMenuRequest;
import com.mannschaft.app.reservation.service.ReservationManageAccessGate;
import com.mannschaft.app.reservation.service.ReservationMenuService;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * 予約メニューコントローラー（F03.4.1 機能E）。
 *
 * <p>管理系 3 エンドポイント（POST/PATCH/DELETE）は
 * {@code @PreAuthorize("@reservationManageAccessGate.canManage(authentication, #teamId)")} の
 * self-gate（ADMIN と MANAGE_RESERVATIONS を持つ在籍中の DEPUTY_ADMIN。CMP-261225-0240）。
 * GET は {@code @PreAuthorize} を付けず Service 層で
 * {@code ReservationViewAccessGuard.assertCanView}（会員 or 公開。非許可 403 = RESERVATION_021）。
 * 無効メニューを含めるかは本クラス（tx の外）で {@link ReservationManageAccessGate#canManage} を評価して渡す。</p>
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/teams/{teamId}/reservation-menus")
@Tag(name = "予約メニュー管理", description = "F03.4.1 チーム予約メニューCRUD（所要時間・提供可否・料金表示のみ）")
@RequiredArgsConstructor
public class ReservationMenuController {

    private final ReservationMenuService menuService;
    /** 予約管理の門（CMP-261225-0240。無効メニューを見せるか）。 */
    private final ReservationManageAccessGate reservationManageAccessGate;
    private final ScopeLifecycleLockService scopeLifecycleLockService;
    private final TeamWaiverScopeLifecycleQuery teamLifecycleQuery;
    private final AuditLogService auditLogService;

    /**
     * メニュー一覧を取得する。会員/公開ユーザーは有効メニューのみ、予約を管理できる人は無効含む全件。
     */
    @GetMapping
    @Operation(summary = "予約メニュー一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<ReservationMenuResponse>>> listMenus(
            @PathVariable Long teamId) {
        Long userId = SecurityUtils.getCurrentUserId();
        List<ReservationMenuResponse> menus = menuService.listMenus(teamId, userId,
                reservationManageAccessGate.canManage(userId, teamId));
        return ResponseEntity.ok(ApiResponse.of(menus));
    }

    /**
     * メニューを作成する（最大20件）。
     */
    @PostMapping
    @Operation(summary = "予約メニュー作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    @PreAuthorize("@reservationManageAccessGate.canManage(authentication, #teamId)")
    public ResponseEntity<ApiResponse<ReservationMenuResponse>> createMenu(
            @PathVariable Long teamId,
            @Valid @RequestBody CreateReservationMenuRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        long generation = authorizeReservationWrite(teamId, userId);
        ReservationMenuResponse response =
                menuService.createMenu(teamId, request, userId, generation);
        recordAudit("RESERVATION_MENU_CREATED", userId, teamId, response.getId());
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * メニューを部分更新する（提供可否 {@code lineIds} 含む）。
     */
    @PatchMapping("/{menuId}")
    @Operation(summary = "予約メニュー更新")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    @PreAuthorize("@reservationManageAccessGate.canManage(authentication, #teamId)")
    public ResponseEntity<ApiResponse<ReservationMenuResponse>> updateMenu(
            @PathVariable Long teamId,
            @PathVariable UUID menuId,
            @Valid @RequestBody UpdateReservationMenuRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        long generation = authorizeReservationWrite(teamId, userId);
        ReservationMenuResponse response =
                menuService.updateMenu(teamId, menuId, request, generation);
        recordAudit("RESERVATION_MENU_UPDATED", userId, teamId, response.getId());
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * メニューを削除する（論理削除・200 OK）。
     */
    @DeleteMapping("/{menuId}")
    @Operation(summary = "予約メニュー削除（論理削除）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "削除成功")
    @PreAuthorize("@reservationManageAccessGate.canManage(authentication, #teamId)")
    public ResponseEntity<ApiResponse<ReservationMenuDeleteResponse>> deleteMenu(
            @PathVariable Long teamId,
            @PathVariable UUID menuId) {
        Long userId = SecurityUtils.getCurrentUserId();
        long generation = authorizeReservationWrite(teamId, userId);
        ReservationMenuDeleteResponse response =
                menuService.deleteMenu(teamId, menuId, generation);
        recordAudit("RESERVATION_MENU_DELETED", userId, teamId, response.getId());
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    private long authorizeReservationWrite(Long teamId, Long userId) {
        // 入力検証より先に認可する既存の門に加え、保存の認可を取得した世代に結び直す。
        long generation = scopeLifecycleLockService.readGeneration(ScopeLifecycleKind.TEAM, teamId);
        reservationManageAccessGate.requireManage(userId, teamId);
        if (teamLifecycleQuery.readCommittedState(teamId).filter(state -> !state.deleted()).isEmpty()) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        return generation;
    }

    /** 書込トランザクションが成功した後、既存の非同期監査ログを発行する。 */
    private void recordAudit(String eventType, Long userId, Long teamId, UUID menuId) {
        auditLogService.record(eventType, userId, null, teamId, null,
                null, null, null, "{\"menuId\":\"" + menuId + "\"}");
    }
}
