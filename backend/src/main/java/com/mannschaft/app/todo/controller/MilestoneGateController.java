package com.mannschaft.app.todo.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.dto.CompletionModeRequest;
import com.mannschaft.app.todo.dto.ForceUnlockRequest;
import com.mannschaft.app.todo.dto.GatesSummaryResponse;
import com.mannschaft.app.todo.dto.MilestoneResponse;
import com.mannschaft.app.todo.dto.ReorderTodosRequest;
import com.mannschaft.app.todo.policy.ProjectAction;
import com.mannschaft.app.todo.security.ProjectAccessGuard;
import com.mannschaft.app.todo.service.MilestoneGateService;
import com.mannschaft.app.todo.service.ProjectService;
import com.mannschaft.app.todo.service.TodoMutationScope;
import com.mannschaft.app.todo.service.TodoWriteLifecycleService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.function.Supplier;

/**
 * F02.7 マイルストーンゲート（関所）Controller。
 *
 * <p>チーム／個人スコープの両方のプロジェクトに対する以下の API を提供する:
 * <ul>
 *   <li>GET {@code /api/v1/teams/{teamId}/projects/{projectId}/gates} — ゲート状態サマリー</li>
 *   <li>PATCH {@code .../milestones/{milestoneId}/completion-mode} — 完了モード切替</li>
 *   <li>PATCH {@code .../milestones/{milestoneId}/force-unlock} — 強制アンロック（ADMIN のみ）</li>
 *   <li>PATCH {@code .../milestones/{milestoneId}/initialize-gate} — ゲート初期化</li>
 *   <li>PATCH {@code .../milestones/{milestoneId}/todos/reorder} — TODO 並び替え</li>
 * </ul>
 * 個人スコープは {@code /api/v1/users/me/projects/{projectId}/...} の対応パスでも利用可能。</p>
 *
 * <p><b>認可</b>: いずれの EP も、先頭で {@link ProjectAccessGuard#authorize} へ操作の名前だけを渡す。
 * 誰に許すか・どう断るかは {@code docs/security/project_access_policy_design.md} の表に従い、ここでは照合しない。</p>
 * <p>マイルストーンがプロジェクトに属することは {@code ProjectService} /
 * {@code MilestoneGateService} 側で検証する（別プロジェクトのものは 404）。
 * 契約は {@code ProjectAccessPolicyMatrixIT} / {@code MilestoneGateScopeContractIT} で固定する。</p>
 */
@Slf4j
@RestController
@Tag(name = "マイルストーンゲート", description = "F02.7 マイルストーンゲート（関所）")
@RequiredArgsConstructor
public class MilestoneGateController {

    private final ProjectService projectService;
    private final MilestoneGateService milestoneGateService;
    private final ProjectAccessGuard projectAccessGuard;
    private final TodoWriteLifecycleService writeLifecycleService;
    private final ScopeLifecycleLockService scopeLifecycleLockService;

    // ============================================================
    // チームスコープ
    // ============================================================

    /**
     * チームプロジェクトのゲートサマリーを取得する。
     */
    @GetMapping("/api/v1/teams/{teamId}/projects/{projectId}/gates")
    @Operation(summary = "ゲート状態サマリー（チーム）")
    public ResponseEntity<ApiResponse<GatesSummaryResponse>> getTeamGatesSummary(
            @PathVariable Long teamId,
            @PathVariable Long projectId) {
        Long userId = SecurityUtils.getCurrentUserId();
        projectAccessGuard.authorize(ProjectAction.VIEW, projectId, TodoScopeType.TEAM, teamId, userId);
        return ResponseEntity.ok(projectService.getGatesSummary(projectId));
    }

    /**
     * チームマイルストーンの完了モードを変更する（ADMIN / DEPUTY_ADMIN）。
     */
    @PatchMapping("/api/v1/teams/{teamId}/projects/{projectId}/milestones/{milestoneId}/completion-mode")
    @Operation(summary = "完了モード切替（チーム・ADMIN/DEPUTY_ADMIN）")
    public ResponseEntity<ApiResponse<MilestoneResponse>> changeTeamCompletionMode(
            @PathVariable Long teamId,
            @PathVariable Long projectId,
            @PathVariable Long milestoneId,
            @Valid @RequestBody CompletionModeRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        TodoMutationScope scope = writeLifecycleService.readGeneration(TodoScopeType.TEAM, teamId);
        projectAccessGuard.authorize(ProjectAction.CONFIGURE_GATE, projectId, TodoScopeType.TEAM, teamId, userId);
        return ResponseEntity.ok(saveTeamGate(scope,
                () -> projectService.changeMilestoneCompletionMode(projectId, milestoneId, request.completionMode())));
    }

    /**
     * チームマイルストーンを強制アンロックする（ADMIN のみ）。
     */
    @PatchMapping("/api/v1/teams/{teamId}/projects/{projectId}/milestones/{milestoneId}/force-unlock")
    @Operation(summary = "強制アンロック（チーム・ADMIN のみ）")
    public ResponseEntity<Void> forceUnlockTeamMilestone(
            @PathVariable Long teamId,
            @PathVariable Long projectId,
            @PathVariable Long milestoneId,
            @Valid @RequestBody ForceUnlockRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        TodoMutationScope scope = writeLifecycleService.readGeneration(TodoScopeType.TEAM, teamId);
        projectAccessGuard.authorize(ProjectAction.FORCE_UNLOCK, projectId, TodoScopeType.TEAM, teamId, userId);
        // F10.3 監査ログ実装時に MILESTONE_FORCE_UNLOCKED を記録する（現状は MilestoneGateService 内のログで代替）
        saveTeamGate(scope, () -> {
            milestoneGateService.forceUnlock(projectId, milestoneId, userId, request.reason());
            return null;
        });
        return ResponseEntity.ok().build();
    }

    /**
     * チームマイルストーンのゲートを初期化する（ADMIN / DEPUTY_ADMIN）。
     */
    @PatchMapping("/api/v1/teams/{teamId}/projects/{projectId}/milestones/{milestoneId}/initialize-gate")
    @Operation(summary = "ゲート初期化（チーム・ADMIN/DEPUTY_ADMIN）")
    public ResponseEntity<Void> initializeTeamGate(
            @PathVariable Long teamId,
            @PathVariable Long projectId,
            @PathVariable Long milestoneId) {
        Long userId = SecurityUtils.getCurrentUserId();
        TodoMutationScope scope = writeLifecycleService.readGeneration(TodoScopeType.TEAM, teamId);
        projectAccessGuard.authorize(ProjectAction.CONFIGURE_GATE, projectId, TodoScopeType.TEAM, teamId, userId);
        saveTeamGate(scope, () -> {
            milestoneGateService.initializeGate(projectId, milestoneId);
            return null;
        });
        return ResponseEntity.ok().build();
    }

    /**
     * チームマイルストーン内の TODO 並び替え（ADMIN / DEPUTY_ADMIN）。
     */
    @PatchMapping("/api/v1/teams/{teamId}/projects/{projectId}/milestones/{milestoneId}/todos/reorder")
    @Operation(summary = "マイルストーン内 TODO 並び替え（チーム・ADMIN/DEPUTY_ADMIN）")
    public ResponseEntity<Void> reorderTeamMilestoneTodos(
            @PathVariable Long teamId,
            @PathVariable Long projectId,
            @PathVariable Long milestoneId,
            @Valid @RequestBody ReorderTodosRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        TodoMutationScope scope = writeLifecycleService.readGeneration(TodoScopeType.TEAM, teamId);
        projectAccessGuard.authorize(ProjectAction.CONFIGURE_GATE, projectId, TodoScopeType.TEAM, teamId, userId);
        saveTeamGate(scope, () -> {
            projectService.reorderTodosInMilestone(projectId, milestoneId, request.todoIds());
            return null;
        });
        return ResponseEntity.ok().build();
    }

    // ============================================================
    // 個人スコープ
    // ============================================================

    /**
     * 個人プロジェクトのゲートサマリーを取得する。
     */
    @GetMapping("/api/v1/users/me/projects/{projectId}/gates")
    @Operation(summary = "ゲート状態サマリー（個人）")
    public ResponseEntity<ApiResponse<GatesSummaryResponse>> getPersonalGatesSummary(
            @PathVariable Long projectId) {
        Long userId = SecurityUtils.getCurrentUserId();
        projectAccessGuard.authorize(ProjectAction.VIEW, projectId, TodoScopeType.PERSONAL, userId, userId);
        return ResponseEntity.ok(projectService.getGatesSummary(projectId));
    }

    /**
     * 個人マイルストーンの完了モードを変更する（持ち主本人）。
     */
    @PatchMapping("/api/v1/users/me/projects/{projectId}/milestones/{milestoneId}/completion-mode")
    @Operation(summary = "完了モード切替（個人）")
    public ResponseEntity<ApiResponse<MilestoneResponse>> changePersonalCompletionMode(
            @PathVariable Long projectId,
            @PathVariable Long milestoneId,
            @Valid @RequestBody CompletionModeRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        projectAccessGuard.authorize(ProjectAction.CONFIGURE_GATE, projectId, TodoScopeType.PERSONAL, userId, userId);
        return ResponseEntity.ok(projectService.changeMilestoneCompletionMode(
                projectId, milestoneId, request.completionMode()));
    }

    /**
     * 個人マイルストーンを強制アンロックする（持ち主本人）。
     */
    @PatchMapping("/api/v1/users/me/projects/{projectId}/milestones/{milestoneId}/force-unlock")
    @Operation(summary = "強制アンロック（個人）")
    public ResponseEntity<Void> forceUnlockPersonalMilestone(
            @PathVariable Long projectId,
            @PathVariable Long milestoneId,
            @Valid @RequestBody ForceUnlockRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        projectAccessGuard.authorize(ProjectAction.FORCE_UNLOCK, projectId, TodoScopeType.PERSONAL, userId, userId);
        milestoneGateService.forceUnlock(projectId, milestoneId, userId, request.reason());
        return ResponseEntity.ok().build();
    }

    /**
     * 個人マイルストーンのゲートを初期化する（持ち主本人）。
     */
    @PatchMapping("/api/v1/users/me/projects/{projectId}/milestones/{milestoneId}/initialize-gate")
    @Operation(summary = "ゲート初期化（個人）")
    public ResponseEntity<Void> initializePersonalGate(
            @PathVariable Long projectId,
            @PathVariable Long milestoneId) {
        Long userId = SecurityUtils.getCurrentUserId();
        projectAccessGuard.authorize(ProjectAction.CONFIGURE_GATE, projectId, TodoScopeType.PERSONAL, userId, userId);
        milestoneGateService.initializeGate(projectId, milestoneId);
        return ResponseEntity.ok().build();
    }

    /**
     * 個人マイルストーン内の TODO 並び替え（持ち主本人）。
     */
    @PatchMapping("/api/v1/users/me/projects/{projectId}/milestones/{milestoneId}/todos/reorder")
    @Operation(summary = "マイルストーン内 TODO 並び替え（個人）")
    public ResponseEntity<Void> reorderPersonalMilestoneTodos(
            @PathVariable Long projectId,
            @PathVariable Long milestoneId,
            @Valid @RequestBody ReorderTodosRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        projectAccessGuard.authorize(ProjectAction.CONFIGURE_GATE, projectId, TodoScopeType.PERSONAL, userId, userId);
        projectService.reorderTodosInMilestone(projectId, milestoneId, request.todoIds());
        return ResponseEntity.ok().build();
    }

    // ============================================================
    // 認可ヘルパー
    // ============================================================

    private <T> T saveTeamGate(TodoMutationScope scope, Supplier<T> operation) {
        writeLifecycleService.requireLiveScope(scope, CommonErrorCode.COMMON_002);
        return scopeLifecycleLockService.withLockedGeneration(
                new ExpectedGeneration(ScopeLifecycleKind.TEAM, scope.scopeId(), scope.generation(), scope.rejectionCode()),
                operation);
    }
}
