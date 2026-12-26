package com.mannschaft.app.admin.controller;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.role.dto.PermissionGroupRequest;
import com.mannschaft.app.role.dto.PermissionGroupResponse;
import com.mannschaft.app.role.service.PermissionGroupAssignmentDenialRecorder;
import com.mannschaft.app.role.service.PermissionGroupService;
import com.mannschaft.app.common.security.AuthorizedInService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 管理者向け権限グループコントローラー。
 * 権限グループのCRUD・複製・メンバー割当/解除を管理する。
 */
@RestController
@RequestMapping("/api/v1/admin/permission-groups")
@Tag(name = "管理 - 権限グループ", description = "F10.1 権限グループ管理API")
@RequiredArgsConstructor
public class AdminPermissionGroupController {

    private final PermissionGroupService permissionGroupService;
    private final AccessControlService accessControlService;
    private final PermissionGroupAssignmentDenialRecorder permissionGroupAssignmentDenialRecorder;

    /**
     * 権限グループ一覧を取得する。
     */
    @GetMapping
    @Operation(summary = "権限グループ一覧取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<PermissionGroupResponse>>> getPermissionGroups(
            @RequestParam String scopeType,
            @RequestParam Long scopeId) {
        // 認可根治 Wave5: 同クラスの作成/削除/割当は checkAdminOrAbove 済みだったが読取のみ素通しだった。
        // 権限グループ構成はスコープの権限設計そのもの（攻撃時の偵察材料）のため、
        // 書込と同水準の ADMIN/DEPUTY_ADMIN 認可を敷く。
        // 追込: 認可の前に scopeType を検証し、不正値による ScopeType.valueOf の
        // IllegalArgumentException（未処理 500）を 400 へ正規化する。
        AdminScopeTypeValidator.requireSupportedScopeType(scopeType);
        accessControlService.checkAdminOrAbove(SecurityUtils.getCurrentUserId(), scopeId, scopeType);
        List<PermissionGroupResponse> groups = permissionGroupService.getPermissionGroups(scopeId, scopeType);
        return ResponseEntity.ok(ApiResponse.of(groups));
    }

    /**
     * 権限グループを作成する。
     */
    @PostMapping
    @Operation(summary = "権限グループ作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<PermissionGroupResponse>> createPermissionGroup(
            @RequestParam String scopeType,
            @RequestParam Long scopeId,
            @Valid @RequestBody PermissionGroupRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        // 束1 権限昇格根治（入口二重防御）: 対象スコープの ADMIN のみ作成可（CMP-261211-1354。DEPUTY_ADMIN は 403）。
        // 追込: 認可の前に scopeType を検証（不正値の未処理 500 → 400）。
        AdminScopeTypeValidator.requireSupportedScopeType(scopeType);
        try {
            accessControlService.checkScopeAdminOnly(userId, scopeId, scopeType);
        } catch (BusinessException denied) {
            // F20.1 §2: 課金権限を含む作成は拒否も監査する。入口で先に拒否するとサービスの課金ガード（CREATE の拒否監査）
            // に届かないため、要求された権限 ID で判定して記録してから同じ 403 を投げ直す。
            permissionGroupAssignmentDenialRecorder.recordCreateDenied(
                    userId, scopeId, scopeType, request.getPermissionIds());
            throw denied;
        }
        ApiResponse<PermissionGroupResponse> response =
                permissionGroupService.createPermissionGroup(scopeId, scopeType, request, userId);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    /**
     * 権限グループを更新する。
     */
    @PutMapping("/{id}")
    @AuthorizedInService
    @Operation(summary = "権限グループ更新")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<PermissionGroupResponse>> updatePermissionGroup(
            @PathVariable Long id,
            @Valid @RequestBody PermissionGroupRequest request) {
        return ResponseEntity.ok(
                permissionGroupService.updatePermissionGroup(id, request, SecurityUtils.getCurrentUserId()));
    }

    /**
     * 権限グループを削除する。
     */
    @DeleteMapping("/{id}")
    @AuthorizedInService
    @Operation(summary = "権限グループ削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> deletePermissionGroup(@PathVariable Long id) {
        permissionGroupService.deletePermissionGroup(id, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }

    /**
     * 権限グループを複製する。
     */
    @PostMapping("/{id}/duplicate")
    @AuthorizedInService
    @Operation(summary = "権限グループ複製")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "複製成功")
    public ResponseEntity<ApiResponse<PermissionGroupResponse>> duplicatePermissionGroup(@PathVariable Long id) {
        Long userId = SecurityUtils.getCurrentUserId();
        ApiResponse<PermissionGroupResponse> response = permissionGroupService.duplicatePermissionGroup(id, userId);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    /**
     * 権限グループにメンバーを割り当てる。
     */
    @PatchMapping("/{id}/assign/{userId}")
    @Operation(summary = "権限グループメンバー割当",
            description = "指定したグループを 1 件だけ追加する（ほかの割当は変えない）。割当済みなら何もしない（200）。"
                    + "他スコープ・存在しないグループは 404 ROLE_006。範囲外機能の閉鎖中に範囲外の権限を含むグループを新しく付けると 403 FEATURE_GATE_001。")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "割当成功（割当済みを含む）")
    public ResponseEntity<ApiResponse<Void>> assignMember(
            @PathVariable Long id,
            @PathVariable Long userId,
            @RequestParam String scopeType,
            @RequestParam Long scopeId) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        // 束1 権限昇格根治（入口二重防御）: 対象スコープの ADMIN のみ割当可（CMP-261211-1354。DEPUTY_ADMIN は 403）。
        // 追込: 認可の前に scopeType を検証（不正値の未処理 500 → 400）。
        AdminScopeTypeValidator.requireSupportedScopeType(scopeType);
        try {
            accessControlService.checkScopeAdminOnly(currentUserId, scopeId, scopeType);
        } catch (BusinessException denied) {
            // F20.1 §2: 課金権限グループの割当は拒否も監査する（指定グループだけで判定し、対象の状態は読まない）。
            permissionGroupAssignmentDenialRecorder.recordAssignmentDenied(currentUserId, userId, scopeId, scopeType, List.of(), List.of(id));
            throw denied;
        }
        // A4-7 T3a（AC-18）: 単件の差分操作。全件置換（List.of(id)）はほかの割当を消していた。
        permissionGroupService.addUserPermissionGroup(id, userId, scopeId, scopeType, currentUserId);
        return ResponseEntity.ok(ApiResponse.of(null));
    }

    /**
     * 権限グループからメンバーを解除する。
     */
    @PatchMapping("/{id}/unassign/{userId}")
    @Operation(summary = "権限グループメンバー解除",
            description = "指定したグループの割当だけを外す（ほかの割当は変えない）。割り当てていなければ何もしない（200）。"
                    + "他スコープ・存在しないグループは 404 ROLE_006。")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "解除成功（未割当を含む）")
    public ResponseEntity<ApiResponse<Void>> unassignMember(
            @PathVariable Long id,
            @PathVariable Long userId,
            @RequestParam String scopeType,
            @RequestParam Long scopeId) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        // 束1 権限昇格根治（入口二重防御）: 対象スコープの ADMIN のみ解除可（CMP-261211-1354。DEPUTY_ADMIN は 403）。
        // 追込: 認可の前に scopeType を検証（不正値の未処理 500 → 400）。
        AdminScopeTypeValidator.requireSupportedScopeType(scopeType);
        try {
            accessControlService.checkScopeAdminOnly(currentUserId, scopeId, scopeType);
        } catch (BusinessException denied) {
            // F20.1 §2: 課金権限グループの解除は拒否も監査する（指定グループだけで判定し、対象の状態は読まない）。
            permissionGroupAssignmentDenialRecorder.recordAssignmentDenied(currentUserId, userId, scopeId, scopeType, List.of(id), List.of());
            throw denied;
        }
        // A4-7 T3a（AC-18）: 指定したグループだけを外す差分操作。従来は id を使わず全割当を消していた。
        permissionGroupService.removeUserPermissionGroup(id, userId, scopeId, scopeType, currentUserId);
        return ResponseEntity.ok(ApiResponse.of(null));
    }
}
