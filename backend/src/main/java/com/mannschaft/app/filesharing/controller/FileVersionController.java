package com.mannschaft.app.filesharing.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.filesharing.dto.CreateVersionRequest;
import com.mannschaft.app.filesharing.dto.FileVersionResponse;
import com.mannschaft.app.filesharing.service.FolderScopeAccessGuard;
import com.mannschaft.app.filesharing.service.SharedFileReadAuthorizer;
import com.mannschaft.app.filesharing.service.SharedFileVersionService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import com.mannschaft.app.common.SecurityUtils;

/**
 * ファイルバージョンコントローラー。ファイルのバージョン管理APIを提供する。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/files/{fileId}/versions")
@Tag(name = "ファイル共有 - バージョン", description = "F05.5 ファイルバージョン管理")
@RequiredArgsConstructor
public class FileVersionController {

    private final SharedFileVersionService versionService;
    /** 大会スコープの存在秘匿つき投稿認可（Controller 前段・tx なし。CMP-261116-0726）。 */
    private final FolderScopeAccessGuard folderScopeAccessGuard;
    /** ファイル閲覧認可（Controller 前段・tx なし。CMP-261124-0159 PR-D1）。 */
    private final SharedFileReadAuthorizer readAuthorizer;


    /**
     * ファイルの全バージョンを取得する。
     */
    @GetMapping
    @Operation(summary = "バージョン一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<FileVersionResponse>>> listVersions(
            @PathVariable Long fileId) {
        readAuthorizer.authorizeFileView(fileId, SecurityUtils.getCurrentUserIdOrNull());
        List<FileVersionResponse> response = versionService.listVersions(fileId);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * ファイルの特定バージョンを取得する。
     */
    @GetMapping("/{versionNumber}")
    @Operation(summary = "バージョン詳細")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<FileVersionResponse>> getVersion(
            @PathVariable Long fileId,
            @PathVariable Integer versionNumber) {
        readAuthorizer.authorizeFileView(fileId, SecurityUtils.getCurrentUserIdOrNull());
        FileVersionResponse response = versionService.getVersion(fileId, versionNumber);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 新しいバージョンをアップロードする。
     */
    @PostMapping
    @Operation(summary = "新バージョンアップロード")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<FileVersionResponse>> createVersion(
            @PathVariable Long fileId,
            @Valid @RequestBody CreateVersionRequest request) {
        Long actorId = SecurityUtils.getCurrentUserId();
        folderScopeAccessGuard.requirePostConcealedByFileId(fileId, actorId);
        FileVersionResponse response = versionService.createVersion(fileId, actorId, request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }
}
