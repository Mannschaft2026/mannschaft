package com.mannschaft.app.corkboard.controller;

import com.mannschaft.app.common.featuregate.AlwaysReachable;
import com.mannschaft.app.common.featuregate.AlwaysReachableCategory;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.corkboard.dto.CorkboardGroupResponse;
import com.mannschaft.app.corkboard.dto.CreateGroupRequest;
import com.mannschaft.app.corkboard.dto.UpdateGroupRequest;
import com.mannschaft.app.corkboard.service.CorkboardGroupService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * コルクボードセクションコントローラー。セクションのCRUDとカード紐付けAPIを提供する。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/corkboards/{boardId}/groups")
@Tag(name = "コルクボードセクション", description = "F09.8 コルクボードセクションCRUD")
@RequiredArgsConstructor
public class CorkboardGroupController {

    private final CorkboardGroupService groupService;

    /**
     * セクションを作成する。
     */
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "βコア機能として常時提供するため")
    @PostMapping
    @Operation(summary = "セクション作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<CorkboardGroupResponse>> createGroup(
            @PathVariable Long boardId, @Valid @RequestBody CreateGroupRequest request) {
        CorkboardGroupResponse response = groupService.createGroup(
                boardId, SecurityUtils.getCurrentUserId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * セクションを更新する。
     */
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "βコア機能として常時提供するため")
    @PutMapping("/{groupId}")
    @Operation(summary = "セクション更新")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<CorkboardGroupResponse>> updateGroup(
            @PathVariable Long boardId, @PathVariable Long groupId,
            @Valid @RequestBody UpdateGroupRequest request) {
        CorkboardGroupResponse response = groupService.updateGroup(
                boardId, SecurityUtils.getCurrentUserId(), groupId, request);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * セクションを削除する。
     */
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "βコア機能として常時提供するため")
    @DeleteMapping("/{groupId}")
    @Operation(summary = "セクション削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> deleteGroup(@PathVariable Long boardId, @PathVariable Long groupId) {
        groupService.deleteGroup(boardId, SecurityUtils.getCurrentUserId(), groupId);
        return ResponseEntity.noContent().build();
    }

    /**
     * カードをセクションに追加する。
     */
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "βコア機能として常時提供するため")
    @PostMapping("/{groupId}/cards/{cardId}")
    @Operation(summary = "カードをセクションに追加")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "追加成功")
    public ResponseEntity<Void> addCardToGroup(
            @PathVariable Long boardId, @PathVariable Long groupId, @PathVariable Long cardId) {
        groupService.addCardToGroup(boardId, SecurityUtils.getCurrentUserId(), groupId, cardId);
        return ResponseEntity.status(HttpStatus.CREATED).build();
    }

    /**
     * カードをセクションから削除する。
     */
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "βコア機能として常時提供するため")
    @DeleteMapping("/{groupId}/cards/{cardId}")
    @Operation(summary = "カードをセクションから削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> removeCardFromGroup(
            @PathVariable Long boardId, @PathVariable Long groupId, @PathVariable Long cardId) {
        groupService.removeCardFromGroup(boardId, SecurityUtils.getCurrentUserId(), groupId, cardId);
        return ResponseEntity.noContent().build();
    }
}
