package com.mannschaft.app.todo.policy;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.todo.ProjectVisibility;
import com.mannschaft.app.todo.TodoScopeType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * プロジェクトの操作の表を実装する<b>唯一の場所</b>（CMP-261230-1946。正本:
 * {@code docs/security/project_access_policy_design.md} §2）。
 *
 * <p>判定するのは式の①「いま所属していて中身を見られる」と②「操作の表で○」。③入口の条件と断り方は
 * {@link com.mannschaft.app.todo.security.ProjectAccessGuard} が持つ。</p>
 *
 * <table>
 *   <caption>チーム・組織のプロジェクト</caption>
 *   <tr><th>操作</th><th>管理者</th><th>副管理者</th><th>一般メンバー（作成者を含む）</th><th>サポーター</th></tr>
 *   <tr><td>VIEW</td><td>○</td><td>○</td><td>○</td><td>「公開」だけ</td></tr>
 *   <tr><td>CREATE / EDIT / EDIT_MILESTONE / COMPLETE_MILESTONE / CONFIGURE_GATE</td>
 *       <td>○</td><td>○</td><td>×</td><td>×</td></tr>
 *   <tr><td>FORCE_UNLOCK</td><td>○</td><td>×</td><td>×</td><td>×</td></tr>
 * </table>
 *
 * <p>ゲスト・脱退した人・部外者は、作成者であっても全操作が×。SYSTEM_ADMIN は特別扱いしない。
 * 個人のプロジェクトは<b>持ち主（{@code scope_id}）だけ</b>が全操作をできる。</p>
 *
 * <p>所属・ロールの判定は {@link ScopeContentAccessGate} に任せ、ここに判定器を作らない。</p>
 */
@Component
@RequiredArgsConstructor
public class ProjectAccessPolicy {

    /** サポーターが見られる公開範囲。 */
    private static final Set<ProjectVisibility> SUPPORTER_VISIBILITIES =
            Collections.unmodifiableSet(EnumSet.of(ProjectVisibility.PUBLIC));
    /** 正式メンバー以上（個人のプロジェクトは持ち主）が見られる公開範囲。 */
    private static final Set<ProjectVisibility> ALL_VISIBILITIES =
            Collections.unmodifiableSet(EnumSet.allOf(ProjectVisibility.class));

    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * そのスコープで見られるプロジェクトの公開範囲。空なら①を満たさない（所属していないか、中身を見られない）。
     */
    public Set<ProjectVisibility> viewableVisibilities(TodoScopeType scopeType, Long scopeId, Long userId) {
        if (userId == null || scopeId == null) {
            return Set.of();
        }
        if (scopeType == TodoScopeType.PERSONAL) {
            return Objects.equals(scopeId, userId) ? ALL_VISIBILITIES : Set.of();
        }
        if (scopeContentAccessGate.isScopeRegularMemberOrAbove(userId, scopeId, scopeType.name())) {
            return ALL_VISIBILITIES;
        }
        return scopeContentAccessGate.canAccessScopeContentWithoutExemption(userId, scopeId, scopeType.name())
                ? SUPPORTER_VISIBILITIES : Set.of();
    }

    /** サポーターが見られる公開範囲（複数のスコープをまとめて検索するとき用）。 */
    public Set<ProjectVisibility> supporterVisibilities() {
        return SUPPORTER_VISIBILITIES;
    }

    /**
     * そのスコープのプロジェクトへの操作を許すか。公開範囲による違いは「見る」だけにあり、
     * {@link #viewableVisibilities} が決める。
     */
    public boolean isAllowedInScope(ProjectAction action, TodoScopeType scopeType, Long scopeId, Long userId) {
        if (action == ProjectAction.VIEW || scopeType == TodoScopeType.PERSONAL) {
            return !viewableVisibilities(scopeType, scopeId, userId).isEmpty();
        }
        if (userId == null || scopeId == null
                || !scopeContentAccessGate.isScopeRegularMemberOrAbove(userId, scopeId, scopeType.name())) {
            return false;
        }
        return switch (action) {
            case FORCE_UNLOCK -> scopeContentAccessGate.isScopeAdmin(userId, scopeId, scopeType.name());
            case VIEW, CREATE, EDIT, EDIT_MILESTONE, COMPLETE_MILESTONE, CONFIGURE_GATE ->
                    scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(userId, scopeId, scopeType.name());
        };
    }
}
