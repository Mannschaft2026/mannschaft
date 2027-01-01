package com.mannschaft.app.todo.controller;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.todo.TodoErrorCode;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.dto.CompletionModeRequest;
import com.mannschaft.app.todo.dto.ForceUnlockRequest;
import com.mannschaft.app.todo.dto.GatesSummaryResponse;
import com.mannschaft.app.todo.dto.MilestoneResponse;
import com.mannschaft.app.todo.dto.ReorderTodosRequest;
import com.mannschaft.app.todo.entity.ProjectEntity;
import com.mannschaft.app.todo.repository.ProjectRepository;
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
 * <p><b>認可</b>（IDOR/BOLA 対策）: いずれの EP も、まず対象プロジェクトを取得して
 * <b>entity 由来のスコープ</b>が path のスコープと一致することを照合し、不一致は 404
 * （{@link TodoErrorCode#PROJECT_NOT_FOUND}）で存在を秘匿する。リクエストのスコープ ID を
 * そのまま信頼しない。</p>
 * <ul>
 *   <li><b>チームスコープ</b>: {@code validateTeamProjectAccess} が scope 束縛 + メンバーシップを検証し、
 *       完了モード切替・ゲート初期化・並び替えは ADMIN/DEPUTY_ADMIN、強制アンロックは ADMIN のみに限定する。</li>
 *   <li><b>個人スコープ</b>: {@link ProjectAccessGuard#validatePersonalProjectAccess} に一元化し、
 *       プロジェクト所有者本人のみに限定する（他ユーザーのプロジェクト ID は 404）。</li>
 * </ul>
 * <p>マイルストーンがプロジェクトに属することは {@code ProjectService} /
 * {@code MilestoneGateService} 側で併せて検証する（別プロジェクトのものは 404）。
 * 契約は {@code TodoPersonalScopeContractIT} / {@code MilestoneGateScopeContractIT} で固定する。</p>
 */
@Slf4j
@RestController
@Tag(name = "マイルストーンゲート", description = "F02.7 マイルストーンゲート（関所）")
@RequiredArgsConstructor
public class MilestoneGateController {

    private final ProjectService projectService;
    private final MilestoneGateService milestoneGateService;
    private final ProjectRepository projectRepository;
    private final AccessControlService accessControlService;
    private final ScopeContentAccessGate scopeContentAccessGate;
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
        validateTeamProjectAccess(userId, teamId, projectId, /* requireAdmin */ false, /* adminOnly */ false);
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
        validateTeamProjectAccess(userId, teamId, projectId, /* requireAdmin */ true, /* adminOnly */ false);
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
        validateTeamProjectAccess(userId, teamId, projectId, /* requireAdmin */ true, /* adminOnly */ true);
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
        validateTeamProjectAccess(userId, teamId, projectId, /* requireAdmin */ true, /* adminOnly */ false);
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
        validateTeamProjectAccess(userId, teamId, projectId, /* requireAdmin */ true, /* adminOnly */ false);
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
        projectAccessGuard.validatePersonalProjectAccess(userId, projectId);
        return ResponseEntity.ok(projectService.getGatesSummary(projectId));
    }

    /**
     * 個人マイルストーンの完了モードを変更する（作成者本人）。
     */
    @PatchMapping("/api/v1/users/me/projects/{projectId}/milestones/{milestoneId}/completion-mode")
    @Operation(summary = "完了モード切替（個人）")
    public ResponseEntity<ApiResponse<MilestoneResponse>> changePersonalCompletionMode(
            @PathVariable Long projectId,
            @PathVariable Long milestoneId,
            @Valid @RequestBody CompletionModeRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        projectAccessGuard.validatePersonalProjectAccess(userId, projectId);
        return ResponseEntity.ok(projectService.changeMilestoneCompletionMode(
                projectId, milestoneId, request.completionMode()));
    }

    /**
     * 個人マイルストーンを強制アンロックする（プロジェクト作成者本人のみ）。
     */
    @PatchMapping("/api/v1/users/me/projects/{projectId}/milestones/{milestoneId}/force-unlock")
    @Operation(summary = "強制アンロック（個人）")
    public ResponseEntity<Void> forceUnlockPersonalMilestone(
            @PathVariable Long projectId,
            @PathVariable Long milestoneId,
            @Valid @RequestBody ForceUnlockRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        projectAccessGuard.validatePersonalProjectAccess(userId, projectId);
        milestoneGateService.forceUnlock(projectId, milestoneId, userId, request.reason());
        return ResponseEntity.ok().build();
    }

    /**
     * 個人マイルストーンのゲートを初期化する（作成者本人）。
     */
    @PatchMapping("/api/v1/users/me/projects/{projectId}/milestones/{milestoneId}/initialize-gate")
    @Operation(summary = "ゲート初期化（個人）")
    public ResponseEntity<Void> initializePersonalGate(
            @PathVariable Long projectId,
            @PathVariable Long milestoneId) {
        Long userId = SecurityUtils.getCurrentUserId();
        projectAccessGuard.validatePersonalProjectAccess(userId, projectId);
        milestoneGateService.initializeGate(projectId, milestoneId);
        return ResponseEntity.ok().build();
    }

    /**
     * 個人マイルストーン内の TODO 並び替え（作成者本人）。
     */
    @PatchMapping("/api/v1/users/me/projects/{projectId}/milestones/{milestoneId}/todos/reorder")
    @Operation(summary = "マイルストーン内 TODO 並び替え（個人）")
    public ResponseEntity<Void> reorderPersonalMilestoneTodos(
            @PathVariable Long projectId,
            @PathVariable Long milestoneId,
            @Valid @RequestBody ReorderTodosRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        projectAccessGuard.validatePersonalProjectAccess(userId, projectId);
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

    /**
     * チームプロジェクトへのアクセスを検証する（IDOR 三重検証）。
     *
     * @param userId        現在ユーザー ID
     * @param teamId        パス上のチーム ID
     * @param projectId     パス上のプロジェクト ID
     * @param requireAdmin  true の場合 ADMIN / DEPUTY_ADMIN のいずれかを要求
     * @param adminOnly     true の場合 ADMIN のみ許可（DEPUTY_ADMIN も不可）
     */
    private void validateTeamProjectAccess(Long userId, Long teamId, Long projectId,
                                            boolean requireAdmin, boolean adminOnly) {
        // プロジェクトが存在し、チームスコープ・スコープ ID が一致することを検証
        ProjectEntity project = projectRepository.findByIdAndDeletedAtIsNull(projectId)
                .orElseThrow(() -> new BusinessException(TodoErrorCode.PROJECT_NOT_FOUND));
        if (project.getScopeType() != TodoScopeType.TEAM || !project.getScopeId().equals(teamId)) {
            // IDOR 防御: 他スコープ ID を推測して叩くケースを NOT_FOUND にまとめる
            throw new BusinessException(TodoErrorCode.PROJECT_NOT_FOUND);
        }

        // メンバーシップ検証
        scopeContentAccessGate.checkScopeContentAccess(userId, teamId, "TEAM");

        if (adminOnly) {
            if (!accessControlService.isAdmin(userId, teamId, "TEAM")) {
                throw new BusinessException(CommonErrorCode.COMMON_002);
            }
        } else if (requireAdmin) {
            accessControlService.checkAdminOrAbove(userId, teamId, "TEAM");
        }
    }

    // 個人プロジェクトの所有権検証は {@link ProjectAccessGuard#validatePersonalProjectAccess} に一元化した
    // （同一ロジックの重複実装を廃し、todo ドメインの認可ガードへ寄せた）。
}
