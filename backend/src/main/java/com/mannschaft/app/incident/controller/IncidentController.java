package com.mannschaft.app.incident.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.incident.service.IncidentCommentService;
import com.mannschaft.app.incident.service.IncidentCommentService.IncidentCommentResponse;
import com.mannschaft.app.incident.service.IncidentAssigneeFacade;
import com.mannschaft.app.incident.service.IncidentService;
import com.mannschaft.app.incident.service.IncidentService.AssignIncidentRequest;
import com.mannschaft.app.incident.service.IncidentService.IncidentAssigneeResponse;
import com.mannschaft.app.incident.service.IncidentService.IncidentResponse;
import com.mannschaft.app.incident.service.IncidentService.IncidentSummaryResponse;
import com.mannschaft.app.incident.service.IncidentService.ReportIncidentRequest;
import com.mannschaft.app.incident.service.IncidentService.UpdateIncidentRequest;
import com.mannschaft.app.incident.service.IncidentStatusHistoryService;
import com.mannschaft.app.incident.service.IncidentStatusHistoryService.IncidentStatusHistoryResponse;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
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
 * インシデント管理コントローラー。
 * インシデントの報告・取得・一覧・更新・ステータス変更・アサイン・削除を提供する。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/incidents")
@RequiredArgsConstructor
public class IncidentController {

    private final IncidentService incidentService;
    private final IncidentAssigneeFacade incidentAssigneeFacade;
    private final IncidentCommentService incidentCommentService;
    private final IncidentStatusHistoryService incidentStatusHistoryService;

    // ========================================
    // 内部DTO定義（ステータス変更リクエスト）
    // ========================================

    /** ステータス変更リクエスト（他ドメインの同名 DTO と OpenAPI のスキーマ名が衝突しないよう、ドメイン名を含める） */
    public record ChangeIncidentStatusRequest(
            @NotNull String status,
            /* 変更コメント。REOPENED では必須（理由） */
            @Size(max = 500) String comment
    ) {}

    // ========================================
    // エンドポイント
    // ========================================

    /**
     * インシデントを報告する。
     * 認可: MEMBER 以上
     */
    @PostMapping
    public ResponseEntity<ApiResponse<IncidentResponse>> reportIncident(
            @Validated @RequestBody ReportIncidentRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        IncidentResponse response = incidentService.reportIncident(userId, request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * インシデントを1件取得する。
     * 認可: MEMBER 以上
     */
    @GetMapping("/{id}")
    public ApiResponse<IncidentResponse> getIncident(@PathVariable Long id) {
        Long userId = SecurityUtils.getCurrentUserId();
        IncidentResponse response = incidentService.getIncident(id, userId);
        return ApiResponse.of(incidentAssigneeFacade.withAssignees(response, userId));
    }

    /**
     * インシデント一覧をフィルタ検索する（ページング対応）。
     * 認可: MEMBER 以上
     */
    @GetMapping
    public PagedResponse<IncidentSummaryResponse> listIncidents(
            @RequestParam String scopeType,
            @RequestParam Long scopeId,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Long userId = SecurityUtils.getCurrentUserId();
        Pageable pageable = PageRequest.of(page, size);
        Page<IncidentSummaryResponse> result =
                incidentService.listIncidents(scopeType, scopeId, status, pageable, userId);
        PagedResponse.PageMeta meta = new PagedResponse.PageMeta(
                result.getTotalElements(),
                result.getNumber(),
                result.getSize(),
                result.getTotalPages()
        );
        return PagedResponse.of(result.getContent(), meta);
    }

    /**
     * インシデントを更新する。
     * 認可: ADMIN または報告者本人
     */
    @PutMapping("/{id}")
    public ApiResponse<IncidentResponse> updateIncident(
            @PathVariable Long id,
            @Validated @RequestBody UpdateIncidentRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        IncidentResponse response = incidentService.updateIncident(id, userId, request);
        return ApiResponse.of(incidentAssigneeFacade.withAssignees(response, userId));
    }

    /**
     * インシデントのステータスを変更する。
     * 認可: 遷移ごとに管理者・担当者・報告者（{@link com.mannschaft.app.incident.IncidentTransitionPolicy}）
     */
    @PatchMapping("/{id}/status")
    public ApiResponse<IncidentResponse> changeStatus(
            @PathVariable Long id,
            @Validated @RequestBody ChangeIncidentStatusRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        IncidentResponse response =
                incidentService.changeStatus(id, userId, request.status(), request.comment());
        return ApiResponse.of(incidentAssigneeFacade.withAssignees(response, userId));
    }

    /**
     * インシデントに担当者をアサインする。
     * 認可: ADMIN 相当
     */
    @PostMapping("/{id}/assign")
    public ApiResponse<IncidentResponse> assignIncident(
            @PathVariable Long id,
            @Validated @RequestBody AssignIncidentRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        IncidentResponse response =
                incidentService.assignIncident(id, request.assigneeId(), request.assigneeType(), userId);
        return ApiResponse.of(incidentAssigneeFacade.withAssignees(response, userId));
    }

    /**
     * インシデントの担当者候補（担当者になれる人から、既に担当の人を除いたもの）を取得する。
     * 認可: ADMIN 相当
     */
    @GetMapping("/{id}/assignee-candidates")
    public ApiResponse<List<IncidentAssigneeResponse>> listAssigneeCandidates(@PathVariable Long id) {
        Long userId = SecurityUtils.getCurrentUserId();
        return ApiResponse.of(incidentAssigneeFacade.listCandidates(id, userId));
    }

    /**
     * インシデントを論理削除する。
     * 認可: ADMIN 相当
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> deleteIncident(@PathVariable Long id) {
        Long userId = SecurityUtils.getCurrentUserId();
        incidentService.deleteIncident(id, userId);
        return ResponseEntity.noContent().build();
    }

    /** インシデントのステータス変更履歴を古い順で取得する。閲覧できる人は詳細と同じ。 */
    @GetMapping("/{id}/status-histories")
    public ResponseEntity<ApiResponse<List<IncidentStatusHistoryResponse>>> listStatusHistories(@PathVariable Long id) {
        Long userId = SecurityUtils.getCurrentUserId();
        return ResponseEntity.ok(ApiResponse.of(incidentStatusHistoryService.listStatusHistories(id, userId)));
    }

    /** インシデントの可視コメントを取得する。 */
    @GetMapping("/{id}/comments")
    public ResponseEntity<ApiResponse<List<IncidentCommentResponse>>> listComments(@PathVariable Long id) {
        Long userId = SecurityUtils.getCurrentUserId();
        List<IncidentCommentResponse> response = incidentCommentService.listComments(id, userId);
        return ResponseEntity.ok(ApiResponse.of(response));
    }
}
