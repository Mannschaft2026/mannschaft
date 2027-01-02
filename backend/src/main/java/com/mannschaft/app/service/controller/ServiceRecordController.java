package com.mannschaft.app.service.controller;

import com.mannschaft.app.supportaccess.web.SupportAccessDenied;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.service.dto.BulkCreateResponse;
import com.mannschaft.app.service.dto.BulkCreateServiceRecordRequest;
import com.mannschaft.app.service.dto.ConfirmResponse;
import com.mannschaft.app.service.dto.CreateServiceRecordRequest;
import com.mannschaft.app.service.dto.DuplicateServiceRecordRequest;
import com.mannschaft.app.service.dto.ExportResponse;
import com.mannschaft.app.service.dto.ReactionRequest;
import com.mannschaft.app.service.dto.ReactionResponse;
import com.mannschaft.app.service.dto.RegisterAttachmentRequest;
import com.mannschaft.app.service.dto.AttachmentResponse;
import com.mannschaft.app.service.dto.ServiceHistorySummaryResponse;
import com.mannschaft.app.service.dto.ServiceRecordResponse;
import com.mannschaft.app.service.dto.UpdateServiceRecordRequest;
import com.mannschaft.app.service.dto.UploadUrlRequest;
import com.mannschaft.app.service.dto.UploadUrlResponse;
import com.mannschaft.app.service.service.MyServiceRecordQueryService;
import com.mannschaft.app.service.service.ServiceRecordExportService;
import com.mannschaft.app.service.service.ServiceRecordMemberNameResolver;
import com.mannschaft.app.service.service.ServiceRecordService;
import com.mannschaft.app.service.service.ServiceRecordWriteAccessGuard;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.format.annotation.DateTimeFormat;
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

import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import com.mannschaft.app.common.SecurityUtils;

/**
 * サービス記録コントローラー。記録のCRUD・一括作成・複製・確定・添付・リアクション・エクスポートAPIを提供する。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1")
@Tag(name = "サービス履歴", description = "F07.1 サービス履歴CRUD・検索・添付・リアクション・エクスポート")
@RequiredArgsConstructor
public class ServiceRecordController {

    private final ServiceRecordService recordService;
    private final ServiceRecordWriteAccessGuard recordWrites;
    private final ServiceRecordExportService exportService;
    private final ServiceRecordMemberNameResolver memberNameResolver;
    private final MyServiceRecordQueryService myRecordQueryService;


    // ==================== 1. サービス記録一覧 ====================

    /**
     * チーム内のサービス履歴一覧を取得する。
     */
    @GetMapping("/teams/{teamId}/service-records")
    @Operation(summary = "サービス記録一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<PagedResponse<ServiceRecordResponse>> listRecords(
            @PathVariable Long teamId,
            @RequestParam(required = false) Long memberUserId,
            @RequestParam(required = false) Long staffUserId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate serviceDateFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate serviceDateTo,
            @RequestParam(required = false) String titleLike,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(defaultValue = "serviceDate,desc") String sort,
            HttpServletRequest httpRequest) {
        String[] sortParts = sort.split(",");
        Sort sortObj = sortParts.length > 1
                ? Sort.by(Sort.Direction.fromString(sortParts[1]), sortParts[0])
                : Sort.by(Sort.Direction.DESC, sortParts[0]);

        // custom_field.{fieldId}={value} パラメータをパース
        Map<Long, String> customFieldFilters = new HashMap<>();
        httpRequest.getParameterMap().forEach((key, values) -> {
            if (key.startsWith("custom_field.") && values.length > 0) {
                try {
                    Long fieldId = Long.parseLong(key.substring("custom_field.".length()));
                    customFieldFilters.put(fieldId, values[0]);
                } catch (NumberFormatException ignored) {
                    // 不正なfieldIdは無視
                }
            }
        });

        Page<ServiceRecordResponse> result = memberNameResolver.withMemberNames(recordService.listRecords(
                teamId, SecurityUtils.getCurrentUserId(), memberUserId, staffUserId, serviceDateFrom, serviceDateTo,
                titleLike, status, customFieldFilters, PageRequest.of(page, size, sortObj)));
        PagedResponse.PageMeta meta = new PagedResponse.PageMeta(
                result.getTotalElements(), result.getNumber(), result.getSize(), result.getTotalPages());
        return ResponseEntity.ok(PagedResponse.of(result.getContent(), meta));
    }

    // ==================== 2. サービス記録作成 ====================

    /**
     * サービス記録を作成する。
     */
    @PostMapping("/teams/{teamId}/service-records")
    @Operation(summary = "サービス記録作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<ServiceRecordResponse>> createRecord(
            @PathVariable Long teamId,
            @Valid @RequestBody CreateServiceRecordRequest request) {
        ServiceRecordResponse response = memberNameResolver.withMemberName(
                recordWrites.createRecord(teamId, SecurityUtils.getCurrentUserId(), request));
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    // ==================== 3. サービス記録一括作成 ====================

    /**
     * サービス記録を一括作成する。
     */
    @PostMapping("/teams/{teamId}/service-records/bulk")
    @Operation(summary = "サービス記録一括作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<BulkCreateResponse>> bulkCreate(
            @PathVariable Long teamId,
            @Valid @RequestBody BulkCreateServiceRecordRequest request) {
        BulkCreateResponse response = recordWrites.bulkCreate(teamId, SecurityUtils.getCurrentUserId(), request);
        HttpStatus httpStatus = response.getFailedCount() != null && response.getFailedCount() > 0
                ? HttpStatus.MULTI_STATUS : HttpStatus.CREATED;
        return ResponseEntity.status(httpStatus).body(ApiResponse.of(response));
    }

    // ==================== 4. サービス記録詳細 ====================

    /**
     * サービス記録詳細を取得する。
     */
    @GetMapping("/teams/{teamId}/service-records/{id}")
    @Operation(summary = "サービス記録詳細")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<ServiceRecordResponse>> getRecord(
            @PathVariable Long teamId,
            @PathVariable Long id) {
        ServiceRecordResponse response = memberNameResolver.withMemberName(
                recordService.getRecord(teamId, id, SecurityUtils.getCurrentUserId()));
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    // ==================== 5. サービス記録更新 ====================

    /**
     * サービス記録を更新する。
     */
    @PutMapping("/teams/{teamId}/service-records/{id}")
    @Operation(summary = "サービス記録更新")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<ServiceRecordResponse>> updateRecord(
            @PathVariable Long teamId,
            @PathVariable Long id,
            @Valid @RequestBody UpdateServiceRecordRequest request) {
        ServiceRecordResponse response = memberNameResolver.withMemberName(recordWrites.updateRecord(
                teamId, id, SecurityUtils.getCurrentUserId(), request));
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    // ==================== 6. 下書き確定 ====================

    /**
     * 下書き記録を確定する。
     */
    @PatchMapping("/teams/{teamId}/service-records/{id}/confirm")
    @Operation(summary = "下書き確定")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "確定成功")
    public ResponseEntity<ApiResponse<ConfirmResponse>> confirmRecord(
            @PathVariable Long teamId,
            @PathVariable Long id) {
        ConfirmResponse response = recordWrites.confirmRecord(teamId, id, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    // ==================== 7. サービス記録削除 ====================

    /**
     * サービス記録を論理削除する。
     */
    @DeleteMapping("/teams/{teamId}/service-records/{id}")
    @Operation(summary = "サービス記録削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> deleteRecord(
            @PathVariable Long teamId,
            @PathVariable Long id) {
        recordWrites.deleteRecord(teamId, id, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }

    // ==================== 8. 記録複製 ====================

    /**
     * 既存記録を複製する。
     */
    @PostMapping("/teams/{teamId}/service-records/{id}/duplicate")
    @Operation(summary = "記録複製")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "複製成功")
    public ResponseEntity<ApiResponse<ServiceRecordResponse>> duplicateRecord(
            @PathVariable Long teamId,
            @PathVariable Long id,
            @RequestBody(required = false) DuplicateServiceRecordRequest request) {
        ServiceRecordResponse response = memberNameResolver.withMemberName(
                recordWrites.duplicateRecord(teamId, id, SecurityUtils.getCurrentUserId(), request));
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    // ==================== 9. メンバー履歴一覧 ====================

    /**
     * 特定メンバーの履歴一覧を取得する。
     */
    @GetMapping("/teams/{teamId}/members/{userId}/service-history")
    @Operation(summary = "メンバー履歴一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<PagedResponse<ServiceRecordResponse>> getMemberHistory(
            @PathVariable Long teamId,
            @PathVariable Long userId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Page<ServiceRecordResponse> result = memberNameResolver.withMemberNames(recordService.getMemberHistory(
                teamId, userId, SecurityUtils.getCurrentUserId(), PageRequest.of(page, size)));
        PagedResponse.PageMeta meta = new PagedResponse.PageMeta(
                result.getTotalElements(), result.getNumber(), result.getSize(), result.getTotalPages());
        return ResponseEntity.ok(PagedResponse.of(result.getContent(), meta));
    }

    // ==================== 10. メンバー履歴サマリー ====================

    /**
     * 特定メンバーの履歴サマリー統計を取得する。
     *
     * <p>{@code months} は 1〜24。Service は月数の分だけ月別の入れ物を作るため、上限が無いと
     * 巨大な値でメモリを使い切れる。範囲外は 400。</p>
     */
    @GetMapping("/teams/{teamId}/members/{userId}/service-history/summary")
    @Operation(summary = "メンバー履歴サマリー")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<ServiceHistorySummaryResponse>> getMemberSummary(
            @PathVariable Long teamId,
            @PathVariable Long userId,
            @RequestParam(defaultValue = "6") @Min(1) @Max(24) int months) {
        ServiceHistorySummaryResponse response = recordService.getMemberSummary(
                teamId, userId, SecurityUtils.getCurrentUserId(), months);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    // ==================== 11. 自分の履歴 ====================

    /**
     * 自分のサービス履歴を全チーム横断で取得する。
     *
     * <p><b>認可（{@link AuthorizedInService} 付与の根拠・認可根治戦役 Wave7 監査済）</b>:
     * 本 EP はリクエストボディを持たず、対象ユーザーはリクエストから受け取らない。
     * サーバ側で確定した {@link com.mannschaft.app.common.SecurityUtils#getCurrentUserId()} を
     * {@code MyServiceRecordQueryService#getMyRecords} 経由で
     * {@code ServiceRecordRepository#findMyRecords} の検索条件（{@code r.memberUserId = :userId}）に
     * 固定して渡すため、他人のサービス記録は構造上取得できない自己スコープ EP である。
     * クエリパラメータ {@code teamId} は「ダッシュボード共有が有効なチームに絞る」ための任意フィルタに
     * すぎず（省略時は今在籍しているチームの全部が対象）、{@code memberUserId} の固定条件を回避する経路にはならない。未ログインは
     * {@code SecurityUtils.getCurrentUserId()} が 401 を投げる。
     * データ依存でない構造的な自己スコープ認可のため白名簿クラス呼び出しを持たず、
     * 本マーカーで監査済であることを明示する。</p>
     */
    @GetMapping("/service-records/me")
    @Operation(summary = "自分のサービス履歴")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @AuthorizedInService
    public ResponseEntity<PagedResponse<ServiceRecordResponse>> getMyRecords(
            @RequestParam(required = false) Long teamId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Page<ServiceRecordResponse> result = memberNameResolver.withMemberNames(myRecordQueryService.getMyRecords(
                SecurityUtils.getCurrentUserId(), teamId, PageRequest.of(page, size)));
        PagedResponse.PageMeta meta = new PagedResponse.PageMeta(
                result.getTotalElements(), result.getNumber(), result.getSize(), result.getTotalPages());
        return ResponseEntity.ok(PagedResponse.of(result.getContent(), meta));
    }

    // ==================== 19. リアクション追加 ====================

    /**
     * リアクションを追加する。
     */
    @PostMapping("/teams/{teamId}/service-records/{id}/reactions")
    @Operation(summary = "リアクション追加")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "追加成功")
    public ResponseEntity<ApiResponse<ReactionResponse>> addReaction(
            @PathVariable Long teamId,
            @PathVariable Long id,
            @Valid @RequestBody ReactionRequest request) {
        ReactionResponse response = recordService.addReaction(teamId, id, SecurityUtils.getCurrentUserId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    // ==================== 20. リアクション削除 ====================

    /**
     * リアクションを削除する。
     */
    @DeleteMapping("/teams/{teamId}/service-records/{id}/reactions")
    @Operation(summary = "リアクション削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> deleteReaction(
            @PathVariable Long teamId,
            @PathVariable Long id) {
        recordService.deleteReaction(teamId, id, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }

    // ==================== 21. アップロードURL発行 ====================

    /**
     * アップロード用 Pre-signed URL を発行する。
     */
    @PostMapping("/teams/{teamId}/service-records/{id}/attachments/upload-url")
    @Operation(summary = "アップロードURL発行")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "発行成功")
    public ResponseEntity<ApiResponse<UploadUrlResponse>> generateUploadUrl(
            @PathVariable Long teamId,
            @PathVariable Long id,
            @Valid @RequestBody UploadUrlRequest request) {
        UploadUrlResponse response = recordService.generateUploadUrl(
                teamId, id, SecurityUtils.getCurrentUserId(), request);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    // ==================== 22. 添付ファイル登録 ====================

    /**
     * 添付ファイルメタデータを登録する。
     */
    @PostMapping("/teams/{teamId}/service-records/{id}/attachments")
    @Operation(summary = "添付ファイル登録")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "登録成功")
    public ResponseEntity<ApiResponse<AttachmentResponse>> registerAttachment(
            @PathVariable Long teamId,
            @PathVariable Long id,
            @Valid @RequestBody RegisterAttachmentRequest request) {
        AttachmentResponse response = recordService.registerAttachment(
                teamId, id, SecurityUtils.getCurrentUserId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    // ==================== 23. 添付ファイル削除 ====================

    /**
     * 添付ファイルを削除する。
     */
    @DeleteMapping("/teams/{teamId}/service-records/{id}/attachments/{attachmentId}")
    @Operation(summary = "添付ファイル削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> deleteAttachment(
            @PathVariable Long teamId,
            @PathVariable Long id,
            @PathVariable Long attachmentId) {
        recordService.deleteAttachment(teamId, id, attachmentId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }

    // ==================== 33. CSVエクスポート ====================

    /**
     * CSV エクスポートする。
     */
    @SupportAccessDenied
    @GetMapping("/teams/{teamId}/service-records/export")
    @Operation(summary = "CSVエクスポート")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "エクスポート成功")
    public ResponseEntity<?> exportCsv(
            @PathVariable Long teamId,
            @RequestParam(required = false) Long memberUserId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate serviceDateFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate serviceDateTo,
            HttpServletResponse httpResponse) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        ExportResponse asyncResult = exportService.exportOrNull(
                teamId, currentUserId, memberUserId, serviceDateFrom, serviceDateTo);

        if (asyncResult != null) {
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.of(asyncResult));
        }

        // ストリーミングレスポンス
        httpResponse.setContentType("text/csv; charset=UTF-8");
        httpResponse.setHeader("Content-Disposition", "attachment; filename=service_records.csv");
        try {
            exportService.writeCsv(teamId, currentUserId, memberUserId, serviceDateFrom, serviceDateTo,
                    httpResponse.getOutputStream());
        } catch (Exception e) {
            return ResponseEntity.internalServerError().build();
        }
        return ResponseEntity.ok().build();
    }
}
