package com.mannschaft.app.todo.security;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.todo.ProjectVisibility;
import com.mannschaft.app.todo.TodoErrorCode;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.entity.ProjectEntity;
import com.mannschaft.app.todo.policy.ProjectAccessPolicy;
import com.mannschaft.app.todo.policy.ProjectAction;
import com.mannschaft.app.todo.repository.ProjectRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * プロジェクトとマイルストーンの認可の<b>唯一の窓口</b>（CMP-261230-1946。正本:
 * {@code docs/security/project_access_policy_design.md}）。
 *
 * <p>最終的な可否 ＝ ①いま所属していて中身を見られる ∧ ②操作の表で○ ∧ ③入口の条件（パスのスコープのもの）。
 * ①②は {@link ProjectAccessPolicy}、③と断り方は本クラスが持つ。入口は {@link #authorize}（1件）・
 * {@link #authorizeScope}（一覧・作成）へ<b>操作の名前だけ</b>を渡し、所属・ロール・公開範囲を自前で照合しない。</p>
 *
 * <p>断り方:</p>
 * <ul>
 *   <li>別の所のプロジェクト・不存在・見られない公開範囲: どの操作でも {@code TODO_001}（404。存在を漏らさない）。</li>
 *   <li>所属していない人（中身を見られない人を含む）・見られるが権限が足りない人: {@code COMMON_002}（403）。</li>
 *   <li>個人のプロジェクト: 持ち主以外は全て {@code TODO_001}（404）。</li>
 * </ul>
 *
 * <p>マイルストーンがそのプロジェクトのものかは、{@code ProjectService}・{@code MilestoneGateService} が
 * {@code findByIdAndProjectId} で確かめる（違えば {@code TODO_007}・404）。</p>
 *
 * <p>窓口は共有 Service ではなく Controller から呼ぶ。Service の中に置くと、自動完了・整合バッチのような
 * 人の操作ではない処理まで断ってしまう。</p>
 */
@Component
@RequiredArgsConstructor
public class ProjectAccessGuard {

    private final ProjectRepository projectRepository;
    private final ProjectAccessPolicy policy;
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final OrganizationService organizationService;

    /**
     * プロジェクト1件（とそのマイルストーン・ゲート）への操作を認可する。
     *
     * @param action    操作の名前
     * @param projectId パスのプロジェクト ID
     * @param scopeType パスのスコープ種別
     * @param scopeId   パスのスコープ ID（個人の入口は操作者本人）
     * @param userId    操作する人
     */
    public void authorize(ProjectAction action, Long projectId, TodoScopeType scopeType, Long scopeId, Long userId) {
        requireActiveOrganization(scopeType, scopeId);
        ProjectEntity project = projectRepository.findByIdAndDeletedAtIsNull(projectId)
                .filter(found -> found.getScopeType() == scopeType && Objects.equals(found.getScopeId(), scopeId))
                .orElseThrow(ProjectAccessGuard::notFound);
        Set<ProjectVisibility> viewable = policy.viewableVisibilities(scopeType, scopeId, userId);
        if (viewable.isEmpty()) {
            throw scopeType == TodoScopeType.PERSONAL ? notFound() : forbidden();
        }
        if (!viewable.contains(project.getVisibility())) {
            throw notFound();
        }
        if (action != ProjectAction.VIEW && !policy.isAllowedInScope(action, scopeType, scopeId, userId)) {
            throw forbidden();
        }
    }

    /**
     * 対象のプロジェクトが決まっていない操作（一覧・作成）を、スコープに対して認可する。
     * 許されなければ 403（{@code COMMON_002}）。
     *
     * @return そのスコープで見られる公開範囲。一覧は、これを検索条件に渡す（取得後に間引くと件数が合わなくなる）
     */
    public Set<ProjectVisibility> authorizeScope(ProjectAction action, TodoScopeType scopeType, Long scopeId, Long userId) {
        requireActiveOrganization(scopeType, scopeId);
        Set<ProjectVisibility> viewable = policy.viewableVisibilities(scopeType, scopeId, userId);
        if (viewable.isEmpty()
                || (action != ProjectAction.VIEW && !policy.isAllowedInScope(action, scopeType, scopeId, userId))) {
            throw forbidden();
        }
        return viewable;
    }

    /** そのスコープで見られる公開範囲（断らずに候補から外す他機能用）。何も見られなければ空。 */
    public Set<ProjectVisibility> findViewableVisibilities(TodoScopeType scopeType, Long scopeId, Long userId) {
        return policy.viewableVisibilities(scopeType, scopeId, userId);
    }

    /**
     * 利用者がプロジェクトを見られるチーム（または組織）をまとめて返す（マイページの集約用）。
     * 照会の数は所属数に比例しない。
     */
    public ViewableProjectScopes findViewableScopes(TodoScopeType scopeType, Long userId) {
        ScopeContentAccessGate.ContentScopes scopes =
                scopeContentAccessGate.findContentScopesWithoutExemption(userId, scopeType.name());
        return new ViewableProjectScopes(scopes.regular(), scopes.supporter(), policy.supporterVisibilities());
    }

    /** いまそのプロジェクトを見られる人だけを残す（通知の宛先用）。 */
    public Set<Long> filterViewers(ProjectEntity project, Collection<Long> userIds) {
        return userIds.stream()
                .filter(userId -> policy.viewableVisibilities(project.getScopeType(), project.getScopeId(), userId)
                        .contains(project.getVisibility()))
                .collect(Collectors.toSet());
    }

    private void requireActiveOrganization(TodoScopeType scopeType, Long scopeId) {
        if (scopeType == TodoScopeType.ORGANIZATION) {
            organizationService.assertActiveOrganizationExists(scopeId);
        }
    }

    private static BusinessException notFound() {
        return new BusinessException(TodoErrorCode.PROJECT_NOT_FOUND);
    }

    private static BusinessException forbidden() {
        return new BusinessException(CommonErrorCode.COMMON_002);
    }
}
