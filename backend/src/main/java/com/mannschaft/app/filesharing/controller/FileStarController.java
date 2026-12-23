package com.mannschaft.app.filesharing.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.security.SelfScopedEndpoint;
import com.mannschaft.app.filesharing.dto.StarResponse;
import com.mannschaft.app.filesharing.service.SharedFileAuxAuthorizer;
import com.mannschaft.app.filesharing.service.SharedFileStarService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import com.mannschaft.app.common.SecurityUtils;

/**
 * ファイルスターコントローラー。ファイルのお気に入り管理APIを提供する。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/files/{fileId}/stars")
@Tag(name = "ファイル共有 - スター", description = "F05.5 ファイルスター管理")
@RequiredArgsConstructor
public class FileStarController {

    private final SharedFileStarService starService;
    /** 付帯機能の認可（Controller 前段・tx なし。CMP-261222-1602）。 */
    private final SharedFileAuxAuthorizer auxAuthorizer;


    /**
     * スターを追加する。
     */
    @PostMapping
    @Operation(summary = "スター追加")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<StarResponse>> addStar(
            @PathVariable Long fileId) {
        Long userId = SecurityUtils.getCurrentUserId();
        auxAuthorizer.authorizeView(fileId, userId);
        StarResponse response = starService.addStar(fileId, userId);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * スターを削除する。
     */
    @DeleteMapping
    @Operation(summary = "スター削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> removeStar(
            @PathVariable Long fileId) {
        Long userId = SecurityUtils.getCurrentUserId();
        auxAuthorizer.authorizeView(fileId, userId);
        starService.removeStar(fileId, userId);
        return ResponseEntity.noContent().build();
    }

    /**
     * ユーザーのスター一覧を取得する。
     */
    @SelfScopedEndpoint("検索条件が SecurityUtils.getCurrentUserId() のみで、リクエストは他ユーザーの識別子を受け取らない"
            + "（SharedFileStarService#listStarsByUser の findByUserIdOrderByCreatedAtDesc が認証主体に束縛される）")
    @GetMapping("/me")
    @Operation(summary = "自分のスター一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<StarResponse>>> listMyStars(
            @PathVariable Long fileId) {
        List<StarResponse> response = starService.listStarsByUser(SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(response));
    }
}
