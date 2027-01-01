package com.mannschaft.app.corkboard.controller;

import com.mannschaft.app.common.featuregate.AlwaysReachable;
import com.mannschaft.app.common.featuregate.AlwaysReachableCategory;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.security.SelfScopedEndpoint;
import com.mannschaft.app.corkboard.dto.CorkboardDetailResponse;
import com.mannschaft.app.corkboard.dto.CorkboardResponse;
import com.mannschaft.app.corkboard.dto.CreateCorkboardRequest;
import com.mannschaft.app.corkboard.dto.UpdateCorkboardRequest;
import com.mannschaft.app.corkboard.service.CorkboardService;
import com.mannschaft.app.corkboard.service.SharedTeamCorkboardQueryService;
import com.mannschaft.app.corkboard.dto.SharedTeamCorkboardPageResponse;
import org.springframework.web.bind.annotation.RequestParam;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Max;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import com.mannschaft.app.common.SecurityUtils;

/**
 * 個人コルクボードコントローラー。
 *
 * <p>認可: 一覧・作成は認証ユーザー自身のスコープ（{@code owner_id = 認証主体}）で閉じる。
 * boardId を受け取る詳細・更新・削除は {@code CorkboardAccessGuard#requireOwnedBoard} で
 * <b>所有者本人のみ</b>に限定し、他者所有・不存在はいずれも 404（{@code CORKBOARD_001}）で
 * 存在を秘匿する。</p>
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/users/me/corkboards")
@Tag(name = "個人コルクボード", description = "F09.8 個人コルクボードCRUD")
@RequiredArgsConstructor
public class MyCorkboardController {

    private final CorkboardService corkboardService;
    private final SharedTeamCorkboardQueryService sharedTeamCorkboardQueryService;


    /**
     * 個人ボード一覧を取得する。
     */
    @SelfScopedEndpoint("一覧のスコープは SecurityUtils.getCurrentUserId() で確定した認証主体固定"
            + "（CorkboardService#listPersonalBoards）")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "βコア機能として常時提供するため")
    @GetMapping
    @Operation(summary = "個人コルクボード一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<CorkboardResponse>>> listBoards() {
        List<CorkboardResponse> boards = corkboardService.listPersonalBoards(SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(boards));
    }

    /** 本人の所属チームの共有ボードを取得する。 */
    @SelfScopedEndpoint("本人の所属と閲覧資格に限定する")
    @GetMapping("/shared-teams")
    @Operation(summary = "所属チームの共有コルクボード一覧", operationId = "listSharedTeamBoards")
    public ResponseEntity<ApiResponse<SharedTeamCorkboardPageResponse>> listSharedTeamBoards(
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return ResponseEntity.ok(ApiResponse.of(sharedTeamCorkboardQueryService.list(
                SecurityUtils.getCurrentUserId(), page, size)));
    }

    /**
     * 個人ボードを作成する。
     */
    @SelfScopedEndpoint("作成先は SecurityUtils.getCurrentUserId() で確定した認証主体固定"
            + "（CorkboardService#createPersonalBoard）")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "βコア機能として常時提供するため")
    @PostMapping
    @Operation(summary = "個人コルクボード作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<CorkboardResponse>> createBoard(
            @Valid @RequestBody CreateCorkboardRequest request) {
        CorkboardResponse response = corkboardService.createPersonalBoard(SecurityUtils.getCurrentUserId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * 個人ボード詳細を取得する（カード・セクション含む）。
     */
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "βコア機能として常時提供するため")
    @GetMapping("/{id}")
    @Operation(summary = "個人コルクボード詳細取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<CorkboardDetailResponse>> getBoard(@PathVariable Long id) {
        CorkboardDetailResponse response = corkboardService.getPersonalBoard(SecurityUtils.getCurrentUserId(), id);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 個人ボードを更新する。
     */
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "βコア機能として常時提供するため")
    @PutMapping("/{id}")
    @Operation(summary = "個人コルクボード更新")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<CorkboardResponse>> updateBoard(
            @PathVariable Long id, @Valid @RequestBody UpdateCorkboardRequest request) {
        CorkboardResponse response = corkboardService.updatePersonalBoard(SecurityUtils.getCurrentUserId(), id, request);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 個人ボードを削除する。
     */
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "βコア機能として常時提供するため")
    @DeleteMapping("/{id}")
    @Operation(summary = "個人コルクボード削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> deleteBoard(@PathVariable Long id) {
        corkboardService.deletePersonalBoard(SecurityUtils.getCurrentUserId(), id);
        return ResponseEntity.noContent().build();
    }
}
