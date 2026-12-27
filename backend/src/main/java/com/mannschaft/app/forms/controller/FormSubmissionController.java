package com.mannschaft.app.forms.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.ErrorResponse;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.forms.dto.CreateFormSubmissionRequest;
import com.mannschaft.app.forms.dto.FormSubmissionResponse;
import com.mannschaft.app.forms.dto.FormUploadUrlRequest;
import com.mannschaft.app.forms.dto.FormUploadUrlResponse;
import com.mannschaft.app.forms.dto.UpdateFormSubmissionRequest;
import com.mannschaft.app.forms.service.FormSubmissionDetailService;
import com.mannschaft.app.forms.service.FormSubmissionService;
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
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.security.AuthorizedInService;

/**
 * フォーム提出コントローラー。提出のCRUD・ステータス遷移APIを提供する。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/{scopeType}/{scopeId}/form-submissions")
@Tag(name = "フォーム提出", description = "F05.7 フォーム提出CRUD・承認管理")
@RequiredArgsConstructor
public class FormSubmissionController {

    private final FormSubmissionService submissionService;
    private final FormSubmissionDetailService detailService;


    /**
     * ユーザーの提出一覧を取得する。
     */
    @GetMapping("/my")
    @Operation(summary = "自分の提出一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<PagedResponse<FormSubmissionResponse>> listMySubmissions(
            @PathVariable String scopeType,
            @PathVariable Long scopeId,
            @RequestParam(required = false) Long templateId,
            @RequestParam(required = false) List<String> status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Page<FormSubmissionResponse> result = submissionService.listMySubmissions(
                SecurityUtils.getCurrentUserId(), scopeType, scopeId, templateId, status, PageRequest.of(page, size));
        PagedResponse.PageMeta meta = new PagedResponse.PageMeta(
                result.getTotalElements(), result.getNumber(), result.getSize(), result.getTotalPages());
        return ResponseEntity.ok(PagedResponse.of(result.getContent(), meta));
    }

    /**
     * 提出詳細を取得する。
     */
    @GetMapping("/{submissionId}")
    @Operation(summary = "提出詳細")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<FormSubmissionResponse>> getSubmission(
            @PathVariable String scopeType,
            @PathVariable Long scopeId,
            @PathVariable Long submissionId) {
        FormSubmissionResponse response = detailService.getSubmission(
                scopeType, scopeId, SecurityUtils.getCurrentUserId(), submissionId);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 提出を作成する。
     */
    @PostMapping
    @Operation(summary = "提出作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<FormSubmissionResponse>> createSubmission(
            @PathVariable String scopeType,
            @PathVariable Long scopeId,
            @Valid @RequestBody CreateFormSubmissionRequest request) {
        FormSubmissionResponse response = submissionService.createSubmission(
                scopeType, scopeId, SecurityUtils.getCurrentUserId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * 提出を更新する。
     *
     * <p>FormSubmissionService#updateSubmission は findByIdAndSubmittedBy で
     * submissionId の提出者を SecurityUtils.getCurrentUserId() と照合してから更新する。</p>
     */
    @AuthorizedInService
    @PutMapping("/{submissionId}")
    @Operation(summary = "提出更新")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
            description = "承認・却下の後（FORM_005）、または提出後の編集を許可していないフォームの提出済み（FORM_008）。"
                    + "即時提出（submitImmediately）のときは、未公開（FORM_006）・提出回数の上限（FORM_007）・締切超過（FORM_012）も",
            content = @io.swagger.v3.oas.annotations.media.Content(mediaType = "application/json",
                    schema = @io.swagger.v3.oas.annotations.media.Schema(implementation = ErrorResponse.class)))
    public ResponseEntity<ApiResponse<FormSubmissionResponse>> updateSubmission(
            @PathVariable String scopeType,
            @PathVariable Long scopeId,
            @PathVariable Long submissionId,
            @Valid @RequestBody UpdateFormSubmissionRequest request) {
        FormSubmissionResponse response = submissionService.updateSubmission(
                scopeType, scopeId, submissionId, SecurityUtils.getCurrentUserId(), request);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 提出を実行する（DRAFT/RETURNED → SUBMITTED 遷移）。
     *
     * <p>F05.7 Phase 11 第一陣: PUT による update + submitImmediately=true 経路の補完として、
     * 既存の DRAFT 提出に対して値を変更せず submit のみ行う専用 API。</p>
     *
     * <p>FormSubmissionService#submit は findByIdAndSubmittedBy で
     * submissionId の提出者を SecurityUtils.getCurrentUserId() と照合してから提出する。</p>
     */
    @AuthorizedInService
    @PostMapping("/{submissionId}/submit")
    @Operation(summary = "提出実行")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "提出成功")
    public ResponseEntity<ApiResponse<FormSubmissionResponse>> submit(
            @PathVariable String scopeType,
            @PathVariable Long scopeId,
            @PathVariable Long submissionId) {
        FormSubmissionResponse response = submissionService.submit(
                scopeType, scopeId, submissionId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * F05.7 Phase 11 第四陣 4-B: 添付ファイル / 署名 PNG の Pre-signed アップロード URL を発行する。
     *
     * <p>field_key に "signature" を含む場合は署名扱い（最大 500KB / image/png のみ）。
     * それ以外は一般ファイル扱い（最大 10MB / pdf, jpeg, png, gif, webp）。</p>
     *
     * <p>FormSubmissionService#presignUploadUrl は findByIdAndSubmittedBy で
     * submissionId の提出者を SecurityUtils.getCurrentUserId() と照合してから URL を発行する。</p>
     */
    @AuthorizedInService
    @PostMapping("/{submissionId}/upload-url")
    @Operation(summary = "添付 Pre-signed URL 発行")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "URL 発行成功")
    public ResponseEntity<ApiResponse<FormUploadUrlResponse>> presignUpload(
            @PathVariable String scopeType,
            @PathVariable Long scopeId,
            @PathVariable Long submissionId,
            @Valid @RequestBody FormUploadUrlRequest request) {
        FormUploadUrlResponse response = submissionService.presignUploadUrl(
                scopeType, scopeId, submissionId, SecurityUtils.getCurrentUserId(), request);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 提出を削除する。
     *
     * <p>FormSubmissionService#deleteSubmission は findByIdAndSubmittedBy で
     * submissionId の提出者を SecurityUtils.getCurrentUserId() と照合してから削除する。</p>
     */
    @AuthorizedInService
    @DeleteMapping("/{submissionId}")
    @Operation(summary = "提出削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
            description = "下書きでない提出は削除できない（FORM_005）",
            content = @io.swagger.v3.oas.annotations.media.Content(mediaType = "application/json",
                    schema = @io.swagger.v3.oas.annotations.media.Schema(implementation = ErrorResponse.class)))
    public ResponseEntity<Void> deleteSubmission(
            @PathVariable String scopeType,
            @PathVariable Long scopeId,
            @PathVariable Long submissionId) {
        submissionService.deleteSubmission(scopeType, scopeId, submissionId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }
}
