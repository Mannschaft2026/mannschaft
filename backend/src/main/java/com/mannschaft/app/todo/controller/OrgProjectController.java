package com.mannschaft.app.todo.controller;

import com.mannschaft.app.todo.security.TodoAccessGuard;
import com.mannschaft.app.todo.policy.ProjectAction;
import com.mannschaft.app.todo.policy.TodoAction;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.config.OrgScopeId;
import com.mannschaft.app.todo.ProjectStatus;
import com.mannschaft.app.todo.ProjectVisibility;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.dto.CreateMilestoneRequest;
import com.mannschaft.app.todo.dto.CreateProjectRequest;
import com.mannschaft.app.todo.dto.MilestoneResponse;
import com.mannschaft.app.todo.dto.ProjectDetailResponse;
import com.mannschaft.app.todo.dto.ProjectResponse;
import com.mannschaft.app.todo.dto.TodoResponse;
import com.mannschaft.app.todo.dto.UpdateMilestoneRequest;
import com.mannschaft.app.todo.dto.UpdateProjectRequest;
import com.mannschaft.app.todo.security.ProjectAccessGuard;
import com.mannschaft.app.todo.service.ProjectService;
import com.mannschaft.app.todo.service.ProjectWriteTransaction;
import com.mannschaft.app.todo.service.TodoMutationScope;
import com.mannschaft.app.todo.service.TodoService;
import com.mannschaft.app.todo.service.TodoWriteLifecycleService;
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
import java.util.Set;

/**
 * 組織プロジェクトコントローラー。組織スコープのプロジェクト・マイルストーン API を提供する。
 *
 * <p>{@link TeamProjectController} の写経。slug / 数値 ID を {@link OrgScopeId} へ正準化して
 * {@link ProjectService} に {@link TodoScopeType#ORGANIZATION} と orgId を渡す。</p>
 *
 * <p><b>認可</b>: 各 EP の先頭で {@link ProjectAccessGuard} へ操作の名前だけを渡す。誰に許すか・どう断るかは
 * {@code docs/security/project_access_policy_design.md} の表に従い、ここでは照合しない。</p>
 */
@RestController
@RequestMapping("/api/v1/organizations/{slug}/projects")
@Tag(name = "プロジェクト（組織）", description = "F02.3 組織プロジェクト管理")
@RequiredArgsConstructor
public class OrgProjectController {

    private final ProjectService projectService;
    private final ProjectWriteTransaction projectWriteTransaction;
    private final TodoWriteLifecycleService lifecycle;
    private final TodoService todoService;
    // 認可の唯一の窓口。各 EP の先頭で操作の名前だけを渡す。
    private final ProjectAccessGuard projectAccessGuard;
    private final TodoAccessGuard todoAccessGuard;

    /**
     * プロジェクト一覧を取得する。
     */
    @GetMapping
    @Operation(summary = "プロジェクト一覧（組織）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<PagedResponse<ProjectResponse>> listProjects(
            @PathVariable("slug") OrgScopeId scopeId,
            @RequestParam(defaultValue = "ACTIVE") String status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Long orgId = scopeId.value();
        Set<ProjectVisibility> visibilities = projectAccessGuard.authorizeScope(
                ProjectAction.VIEW, TodoScopeType.ORGANIZATION, orgId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(projectService.listProjects(
                TodoScopeType.ORGANIZATION, orgId, ProjectStatus.valueOf(status), visibilities, page, size));
    }

    /**
     * プロジェクトを作成する。
     */
    @PostMapping
    @Operation(summary = "プロジェクト作成（組織）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<ProjectResponse>> createProject(
            @PathVariable("slug") OrgScopeId scopeId,
            @Valid @RequestBody CreateProjectRequest request) {
        Long orgId = scopeId.value();
        TodoMutationScope scope = lifecycle.readGeneration(TodoScopeType.ORGANIZATION, orgId);
        Long userId = SecurityUtils.getCurrentUserId();
        projectAccessGuard.authorizeScope(
                ProjectAction.CREATE, TodoScopeType.ORGANIZATION, orgId, userId);
        lifecycle.requireLiveScope(scope, CommonErrorCode.COMMON_002);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(projectWriteTransaction.write(scope, () ->
                        projectService.createProject(TodoScopeType.ORGANIZATION, orgId, request, userId)));
    }

    /**
     * プロジェクト詳細を取得する。
     */
    @GetMapping("/{id}")
    @Operation(summary = "プロジェクト詳細（組織）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<ProjectDetailResponse>> getProject(
            @PathVariable("slug") OrgScopeId scopeId,
            @PathVariable Long id) {
        Long orgId = scopeId.value();
        projectAccessGuard.authorize(
                ProjectAction.VIEW, id, TodoScopeType.ORGANIZATION, orgId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(projectService.getProject(id));
    }

    /**
     * プロジェクトを更新する。
     */
    @PutMapping("/{id}")
    @Operation(summary = "プロジェクト更新（組織）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<ProjectResponse>> updateProject(
            @PathVariable("slug") OrgScopeId scopeId,
            @PathVariable Long id,
            @Valid @RequestBody UpdateProjectRequest request) {
        Long orgId = scopeId.value();
        TodoMutationScope scope = lifecycle.readGeneration(TodoScopeType.ORGANIZATION, orgId);
        projectAccessGuard.authorize(
                ProjectAction.EDIT, id, TodoScopeType.ORGANIZATION, orgId, SecurityUtils.getCurrentUserId());
        lifecycle.requireLiveScope(scope, CommonErrorCode.COMMON_002);
        return ResponseEntity.ok(projectWriteTransaction.write(scope, () -> projectService.updateProject(id, request)));
    }

    /**
     * プロジェクトを削除する（論理削除）。
     */
    @DeleteMapping("/{id}")
    @Operation(summary = "プロジェクト削除（組織）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> deleteProject(
            @PathVariable("slug") OrgScopeId scopeId,
            @PathVariable Long id) {
        Long orgId = scopeId.value();
        TodoMutationScope scope = lifecycle.readGeneration(TodoScopeType.ORGANIZATION, orgId);
        projectAccessGuard.authorize(
                ProjectAction.EDIT, id, TodoScopeType.ORGANIZATION, orgId, SecurityUtils.getCurrentUserId());
        lifecycle.requireLiveScope(scope, CommonErrorCode.COMMON_002);
        projectWriteTransaction.run(scope, () -> projectService.deleteProject(id));
        return ResponseEntity.noContent().build();
    }

    /**
     * プロジェクトを手動完了にする。
     */
    @PatchMapping("/{id}/complete")
    @Operation(summary = "プロジェクト手動完了（組織）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "完了成功")
    public ResponseEntity<ApiResponse<ProjectResponse>> completeProject(
            @PathVariable("slug") OrgScopeId scopeId,
            @PathVariable Long id) {
        Long orgId = scopeId.value();
        TodoMutationScope scope = lifecycle.readGeneration(TodoScopeType.ORGANIZATION, orgId);
        projectAccessGuard.authorize(
                ProjectAction.EDIT, id, TodoScopeType.ORGANIZATION, orgId, SecurityUtils.getCurrentUserId());
        lifecycle.requireLiveScope(scope, CommonErrorCode.COMMON_002);
        return ResponseEntity.ok(projectWriteTransaction.write(scope, () -> projectService.completeProject(id)));
    }

    /**
     * 完了プロジェクトを再開する。
     */
    @PatchMapping("/{id}/reopen")
    @Operation(summary = "プロジェクト再開（組織）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "再開成功")
    public ResponseEntity<ApiResponse<ProjectResponse>> reopenProject(
            @PathVariable("slug") OrgScopeId scopeId,
            @PathVariable Long id) {
        Long orgId = scopeId.value();
        TodoMutationScope scope = lifecycle.readGeneration(TodoScopeType.ORGANIZATION, orgId);
        projectAccessGuard.authorize(
                ProjectAction.EDIT, id, TodoScopeType.ORGANIZATION, orgId, SecurityUtils.getCurrentUserId());
        lifecycle.requireLiveScope(scope, CommonErrorCode.COMMON_002);
        return ResponseEntity.ok(projectWriteTransaction.write(scope, () -> projectService.reopenProject(id)));
    }

    // --- マイルストーン ---

    /**
     * マイルストーン一覧を取得する。
     */
    @GetMapping("/{id}/milestones")
    @Operation(summary = "マイルストーン一覧（組織）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<MilestoneResponse>>> listMilestones(
            @PathVariable("slug") OrgScopeId scopeId,
            @PathVariable Long id) {
        Long orgId = scopeId.value();
        projectAccessGuard.authorize(
                ProjectAction.VIEW, id, TodoScopeType.ORGANIZATION, orgId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(projectService.listMilestones(id));
    }

    /**
     * マイルストーンを作成する。
     */
    @PostMapping("/{id}/milestones")
    @Operation(summary = "マイルストーン作成（組織）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<MilestoneResponse>> createMilestone(
            @PathVariable("slug") OrgScopeId scopeId,
            @PathVariable Long id,
            @Valid @RequestBody CreateMilestoneRequest request) {
        Long orgId = scopeId.value();
        TodoMutationScope scope = lifecycle.readGeneration(TodoScopeType.ORGANIZATION, orgId);
        projectAccessGuard.authorize(
                ProjectAction.EDIT_MILESTONE, id, TodoScopeType.ORGANIZATION, orgId, SecurityUtils.getCurrentUserId());
        lifecycle.requireLiveScope(scope, CommonErrorCode.COMMON_002);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(projectWriteTransaction.write(scope, () -> projectService.createMilestone(id, request)));
    }

    /**
     * マイルストーンを更新する。
     */
    @PutMapping("/{id}/milestones/{mid}")
    @Operation(summary = "マイルストーン更新（組織）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<MilestoneResponse>> updateMilestone(
            @PathVariable("slug") OrgScopeId scopeId,
            @PathVariable Long id,
            @PathVariable Long mid,
            @Valid @RequestBody UpdateMilestoneRequest request) {
        Long orgId = scopeId.value();
        TodoMutationScope scope = lifecycle.readGeneration(TodoScopeType.ORGANIZATION, orgId);
        projectAccessGuard.authorize(
                ProjectAction.EDIT_MILESTONE, id, TodoScopeType.ORGANIZATION, orgId, SecurityUtils.getCurrentUserId());
        lifecycle.requireLiveScope(scope, CommonErrorCode.COMMON_002);
        return ResponseEntity.ok(projectWriteTransaction.write(scope,
                () -> projectService.updateMilestone(id, mid, request)));
    }

    /**
     * マイルストーンを削除する。
     */
    @DeleteMapping("/{id}/milestones/{mid}")
    @Operation(summary = "マイルストーン削除（組織）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> deleteMilestone(
            @PathVariable("slug") OrgScopeId scopeId,
            @PathVariable Long id,
            @PathVariable Long mid) {
        Long orgId = scopeId.value();
        TodoMutationScope scope = lifecycle.readGeneration(TodoScopeType.ORGANIZATION, orgId);
        projectAccessGuard.authorize(
                ProjectAction.EDIT_MILESTONE, id, TodoScopeType.ORGANIZATION, orgId, SecurityUtils.getCurrentUserId());
        lifecycle.requireLiveScope(scope, CommonErrorCode.COMMON_002);
        projectWriteTransaction.run(scope, () -> projectService.deleteMilestone(id, mid));
        return ResponseEntity.noContent().build();
    }

    /**
     * マイルストーンを完了にする。
     */
    @PatchMapping("/{id}/milestones/{mid}/complete")
    @Operation(summary = "マイルストーン完了（組織）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "完了成功")
    public ResponseEntity<ApiResponse<MilestoneResponse>> completeMilestone(
            @PathVariable("slug") OrgScopeId scopeId,
            @PathVariable Long id,
            @PathVariable Long mid) {
        Long orgId = scopeId.value();
        TodoMutationScope scope = lifecycle.readGeneration(TodoScopeType.ORGANIZATION, orgId);
        projectAccessGuard.authorize(
                ProjectAction.COMPLETE_MILESTONE, id, TodoScopeType.ORGANIZATION, orgId, SecurityUtils.getCurrentUserId());
        lifecycle.requireLiveScope(scope, CommonErrorCode.COMMON_002);
        return ResponseEntity.ok(projectWriteTransaction.write(scope,
                () -> projectService.completeMilestone(id, mid)));
    }

    /**
     * プロジェクト内の TODO 一覧を取得する。
     */
    @GetMapping("/{id}/todos")
    @Operation(summary = "プロジェクト内TODO一覧（組織）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<TodoResponse>>> listProjectTodos(
            @PathVariable("slug") OrgScopeId scopeId,
            @PathVariable Long id) {
        Long orgId = scopeId.value();
        projectAccessGuard.authorize(
                ProjectAction.VIEW, id, TodoScopeType.ORGANIZATION, orgId, SecurityUtils.getCurrentUserId());
        // プロジェクトを見られても TODO を見られるとは限らない（サポーターは TODO を見られない）
        todoAccessGuard.authorizeScope(
                TodoAction.VIEW, TodoScopeType.ORGANIZATION, orgId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(todoService.listProjectTodos(id));
    }
}
