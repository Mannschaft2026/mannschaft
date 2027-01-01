package com.mannschaft.app.circulation.controller;

import com.mannschaft.app.circulation.dto.AttachmentResponse;
import com.mannschaft.app.circulation.dto.CirculationAttachmentDownloadUrlResponse;
import com.mannschaft.app.circulation.dto.CirculationAttachmentPresignRequest;
import com.mannschaft.app.circulation.dto.CirculationAttachmentPresignResponse;
import com.mannschaft.app.circulation.dto.CreateAttachmentRequest;
import com.mannschaft.app.circulation.service.CirculationAttachmentRegistrationService;
import com.mannschaft.app.circulation.service.CirculationService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.supportaccess.web.SupportAccessDenied;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 回覧添付ファイルコントローラー。回覧文書の添付ファイル管理APIを提供する。
 */
@RestController
@RequestMapping("/api/v1/circulations/{documentId}/attachments")
@Tag(name = "回覧添付ファイル", description = "F05.2 回覧文書の添付ファイル管理")
@RequiredArgsConstructor
public class CirculationAttachmentController {

    private final CirculationService circulationService;
    private final CirculationAttachmentRegistrationService attachmentRegistrationService;
    private final com.mannschaft.app.circulation.service.CirculationScopeAccessGuard scopeAccessGuard;

    /**
     * 添付ファイル一覧を取得する。
     */
    @GetMapping
    @Operation(summary = "添付ファイル一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<AttachmentResponse>>> listAttachments(
            @PathVariable Long documentId) {
        // CMP-261206-0222: 文書のスコープの中身を読めない相手は不在と同一応答
        scopeAccessGuard.requireReadableDocumentScopeOrNotFound(SecurityUtils.getCurrentUserIdOrNull(),
                circulationService.findDocumentScope(documentId),
                com.mannschaft.app.circulation.CirculationErrorCode.DOCUMENT_NOT_FOUND);
        List<AttachmentResponse> attachments = circulationService.listAttachments(documentId);
        return ResponseEntity.ok(ApiResponse.of(attachments));
    }

    /**
     * 添付ファイル1件のダウンロード URL を取得する（CMP-261225-1536）。
     *
     * <p>応答の短期署名 URL は第三者がそのまま使える資格情報なので、サポート閲覧の代理中は拒否する
     * （F10.9 戦役 Z-B。書出しは全禁止）。</p>
     */
    @SupportAccessDenied
    @GetMapping("/{attachmentId}/download-url")
    @Operation(summary = "添付ファイルのダウンロード URL 取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "発行成功")
    public ResponseEntity<ApiResponse<CirculationAttachmentDownloadUrlResponse>> getAttachmentDownloadUrl(
            @PathVariable Long documentId,
            @PathVariable Long attachmentId) {
        // CMP-261206-0222: 文書のスコープの中身を読めない相手は不在と同一応答
        scopeAccessGuard.requireReadableDocumentScopeOrNotFound(SecurityUtils.getCurrentUserIdOrNull(),
                circulationService.findDocumentScope(documentId),
                com.mannschaft.app.circulation.CirculationErrorCode.DOCUMENT_NOT_FOUND);
        return ResponseEntity.ok(ApiResponse.of(
                circulationService.generateAttachmentDownloadUrl(documentId, attachmentId)));
    }

    /**
     * アップロード済みのファイルを添付として登録する（下書きのみ）。同じ fileKey の再送には登録済みの添付を返す。
     */
    @PostMapping
    @Operation(summary = "添付ファイル追加")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "追加成功")
    public ResponseEntity<ApiResponse<AttachmentResponse>> addAttachment(
            @PathVariable Long documentId,
            @Valid @RequestBody CreateAttachmentRequest request) {
        Long actorId = SecurityUtils.getCurrentUserId();
        scopeAccessGuard.requireReadableDocumentScope(actorId, circulationService.findDocumentScope(documentId));
        AttachmentResponse response = attachmentRegistrationService.register(documentId, actorId, request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * F13 Phase 5-a: 添付ファイルアップロード用の Presigned URL を発行する。
     *
     * <p>クライアントはこのエンドポイントで {@code uploadUrl} と {@code fileKey} を取得し、
     * {@code uploadUrl} を使って R2 に直接 PUT する。完了後、{@code fileKey} を
     * {@code POST /api/v1/circulations/{documentId}/attachments} に渡してメタデータを登録する。</p>
     */
    @PostMapping("/upload-url")
    @Operation(summary = "添付ファイルアップロード用 presigned URL 発行")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "発行成功")
    public ResponseEntity<ApiResponse<CirculationAttachmentPresignResponse>> presignUpload(
            @PathVariable Long documentId,
            @Valid @RequestBody CirculationAttachmentPresignRequest request) {
        scopeAccessGuard.requireReadableDocumentScope(SecurityUtils.getCurrentUserId(),
                circulationService.findDocumentScope(documentId));
        CirculationAttachmentPresignResponse response =
                circulationService.presignAttachmentUpload(documentId, request);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 添付ファイルを削除する（DRAFT 段階のみ）。
     *
     * <p>F05.2 Phase 11 第三陣 3-B: 文書作成者が DRAFT 状態の添付を削除する。
     * R2 オブジェクトはベストエフォートで削除し、監査ログ
     * {@code CIRCULATION_ATTACHMENT_DELETED} を発火する。</p>
     */
    @DeleteMapping("/{attachmentId}")
    @Operation(summary = "添付ファイル削除（DRAFT のみ）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> deleteAttachment(
            @PathVariable Long documentId,
            @PathVariable Long attachmentId) {
        Long actorId = SecurityUtils.getCurrentUserId();
        CirculationService.DocumentScope scope = scopeAccessGuard.requireReadableDocumentScope(
                actorId, circulationService.findDocumentScope(documentId));
        circulationService.removeAttachment(
                scope.scopeType(), scope.scopeId(), documentId, attachmentId, actorId);
        return ResponseEntity.noContent().build();
    }
}
