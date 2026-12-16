package com.mannschaft.app.circulation.controller;

import com.mannschaft.app.circulation.dto.CreateDocumentRequest;
import com.mannschaft.app.circulation.dto.DocumentResponse;
import com.mannschaft.app.circulation.dto.DocumentStatsResponse;
import com.mannschaft.app.circulation.dto.UpdateDocumentRequest;
import com.mannschaft.app.circulation.service.CirculationScopeAccessGuard;
import com.mannschaft.app.circulation.service.CirculationService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.PagedResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.mannschaft.app.common.SecurityUtils;

/**
 * 組織回覧文書コントローラー。組織スコープの回覧文書CRUD・ステータス管理APIを提供する。
 */
@RestController
@RequestMapping("/api/v1/organizations/{orgId}/circulations")
@Tag(name = "回覧板（組織）", description = "F05.2 組織スコープの回覧文書管理")
@RequiredArgsConstructor
public class OrgCirculationDocumentController {

    private static final String SCOPE_TYPE = "ORGANIZATION";

    private final CirculationService circulationService;
    private final CirculationScopeAccessGuard scopeAccessGuard;


    /**
     * 回覧文書一覧を取得する。
     */
    @GetMapping
    @Operation(summary = "組織回覧文書一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<PagedResponse<DocumentResponse>> listDocuments(
            @PathVariable Long orgId,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        // CMP-261206-0222: スコープの中身を読めない相手（退団者・非公開チームの MEMBER 未満）は 403
        scopeAccessGuard.requireReadableScopeForList(SecurityUtils.getCurrentUserId(), SCOPE_TYPE, orgId);
        Page<DocumentResponse> result = circulationService.listDocuments(
                SCOPE_TYPE, orgId, status, PageRequest.of(page, size));
        PagedResponse.PageMeta meta = new PagedResponse.PageMeta(
                result.getTotalElements(), result.getNumber(), result.getSize(), result.getTotalPages());
        return ResponseEntity.ok(PagedResponse.of(result.getContent(), meta));
    }

    /**
     * 回覧文書詳細を取得する。
     */
    @GetMapping("/{documentId}")
    @Operation(summary = "組織回覧文書詳細")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<DocumentResponse>> getDocument(
            @PathVariable Long orgId,
            @PathVariable Long documentId) {
        // CMP-261126-2258: URL のスコープの所属者でなければ、不在と同一応答（他テナントの存在を漏らさない）
        scopeAccessGuard.requireScopeMemberOrNotFound(SecurityUtils.getCurrentUserId(), SCOPE_TYPE, orgId);
        DocumentResponse response = circulationService.getDocument(SCOPE_TYPE, orgId, documentId);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 回覧文書を作成する。
     */
    @PostMapping
    @Operation(summary = "組織回覧文書作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<DocumentResponse>> createDocument(
            @PathVariable Long orgId,
            @Valid @RequestBody CreateDocumentRequest request) {
        DocumentResponse response = circulationService.createDocument(
                SCOPE_TYPE, orgId, SecurityUtils.getCurrentUserId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * 回覧文書を更新する（Phase 11 第三陣 3-A）。
     */
    @PatchMapping("/{documentId}")
    @Operation(summary = "組織回覧文書更新")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<DocumentResponse>> updateDocument(
            @PathVariable Long orgId,
            @PathVariable Long documentId,
            @Valid @RequestBody UpdateDocumentRequest request) {
        DocumentResponse response = circulationService.updateDocument(SCOPE_TYPE, orgId, documentId, request);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 回覧文書を公開する。
     */
    @PostMapping("/{documentId}/activate")
    @Operation(summary = "組織回覧文書公開")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "公開成功")
    public ResponseEntity<ApiResponse<DocumentResponse>> activateDocument(
            @PathVariable Long orgId,
            @PathVariable Long documentId) {
        DocumentResponse response = circulationService.activateDocument(SCOPE_TYPE, orgId, documentId);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 回覧文書をキャンセルする（Phase 11 第三陣 3-A）。
     */
    @PostMapping("/{documentId}/cancel")
    @Operation(summary = "組織回覧文書キャンセル")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "キャンセル成功")
    public ResponseEntity<ApiResponse<DocumentResponse>> cancelDocument(
            @PathVariable Long orgId,
            @PathVariable Long documentId) {
        DocumentResponse response = circulationService.cancelDocument(SCOPE_TYPE, orgId, documentId);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 回覧文書を削除する（Phase 11 第三陣 3-A）。
     */
    @DeleteMapping("/{documentId}")
    @Operation(summary = "組織回覧文書削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> deleteDocument(
            @PathVariable Long orgId,
            @PathVariable Long documentId) {
        circulationService.deleteDocument(SCOPE_TYPE, orgId, documentId);
        return ResponseEntity.noContent().build();
    }

    /**
     * 回覧文書統計を取得する（Phase 11 第三陣 3-A）。
     */
    @GetMapping("/stats")
    @Operation(summary = "組織回覧統計")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<DocumentStatsResponse>> getStats(
            @PathVariable Long orgId) {
        DocumentStatsResponse response = circulationService.getStats(SCOPE_TYPE, orgId);
        return ResponseEntity.ok(ApiResponse.of(response));
    }
}
