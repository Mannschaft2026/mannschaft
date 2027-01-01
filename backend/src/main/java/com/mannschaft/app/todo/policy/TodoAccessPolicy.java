package com.mannschaft.app.todo.policy;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.repository.TodoAssigneeRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * TODO の操作の表を実装する<b>唯一の場所</b>（CMP-261230-1248。正本: {@code docs/security/todo_access_policy_design.md} §2.1）。
 *
 * <p>判定するのは式の①「いま所属していて中身を見られる」と②「操作の表で○」。③入口の条件と断り方は
 * {@link com.mannschaft.app.todo.security.TodoAccessGuard} が持つ。</p>
 *
 * <table>
 *   <caption>チーム・組織の TODO</caption>
 *   <tr><th>操作</th><th>管理者・副管理者</th><th>作成者</th><th>担当者</th><th>その他の一般メンバー</th></tr>
 *   <tr><td>VIEW / PROGRESS / ASSIGN</td><td>○</td><td>○</td><td>○</td><td>○</td></tr>
 *   <tr><td>EDIT</td><td>○</td><td>○</td><td>○</td><td>×</td></tr>
 *   <tr><td>DELETE / RESTORE</td><td>○</td><td>○</td><td>×</td><td>×</td></tr>
 *   <tr><td>CREATE</td><td>○</td><td>—</td><td>—</td><td>○</td></tr>
 * </table>
 *
 * <p>サポーター・ゲスト・脱退した人・部外者は、作成者や担当者であっても全操作が×。SYSTEM_ADMIN は特別扱いしない。
 * 個人の TODO は<b>持ち主（{@code scope_id}）だけ</b>が全操作をできる。シフト由来の TODO は {@code created_by} が
 * 本人と限らないため、{@code created_by} で持ち主を判定してはならない。</p>
 *
 * <p>所属・ロールの判定は {@link ScopeContentAccessGate} に任せ、ここに判定器を作らない。</p>
 */
@Component
@RequiredArgsConstructor
public class TodoAccessPolicy {

    private final ScopeContentAccessGate scopeContentAccessGate;
    private final TodoAssigneeRepository assigneeRepository;

    /**
     * 式の①: いま所属していて TODO を見られる人か。チーム・組織は正式メンバー以上（サポーター・ゲストを除く）、
     * 個人は持ち主本人。
     */
    public boolean belongsTo(TodoScopeType scopeType, Long scopeId, Long userId) {
        if (userId == null || scopeId == null) {
            return false;
        }
        if (scopeType == TodoScopeType.PERSONAL) {
            return Objects.equals(scopeId, userId);
        }
        return scopeContentAccessGate.isScopeRegularMemberOrAbove(userId, scopeId, scopeType.name());
    }

    /** ①を満たす管理者・副管理者か（個人の TODO は持ち主本人）。 */
    public boolean isManager(TodoScopeType scopeType, Long scopeId, Long userId) {
        return belongsTo(scopeType, scopeId, userId) && hasManagerRole(scopeType, scopeId, userId);
    }

    /** 1件の TODO への操作を許すか（①∧②）。 */
    public boolean isAllowed(TodoAction action, TodoTarget target, Long userId) {
        return !filterAllowed(action, target.scopeType(), target.scopeId(), List.of(target), userId).isEmpty();
    }

    /** スコープに対する操作（作成・一覧など、対象の TODO が決まっていないもの）を許すか。 */
    public boolean isAllowedInScope(TodoAction action, TodoScopeType scopeType, Long scopeId, Long userId) {
        return belongsTo(scopeType, scopeId, userId)
                && (scopeType == TodoScopeType.PERSONAL || isOpenToEveryMember(action)
                        || hasManagerRole(scopeType, scopeId, userId));
    }

    /**
     * 同じスコープの複数の TODO のうち、操作を許すものの ID。所属・ロールの照会は件数によらず1回、
     * 担当者の照会も1回で済む（N+1 にしない）。
     */
    public Set<Long> filterAllowed(TodoAction action, TodoScopeType scopeType, Long scopeId,
                                   Collection<TodoTarget> targets, Long userId) {
        if (targets.isEmpty() || !belongsTo(scopeType, scopeId, userId)) {
            return Set.of();
        }
        Set<Long> allowed = new HashSet<>();
        Set<Long> remaining = new HashSet<>();
        for (TodoTarget target : targets) {
            if (target.scopeType() != scopeType || !Objects.equals(target.scopeId(), scopeId)) {
                continue;
            }
            if (scopeType == TodoScopeType.PERSONAL || isOpenToEveryMember(action)
                    || Objects.equals(target.createdBy(), userId)) {
                allowed.add(target.todoId());
            } else {
                remaining.add(target.todoId());
            }
        }
        if (action == TodoAction.EDIT && !remaining.isEmpty()) {
            assigneeRepository.findTodoIdsAssignedTo(userId, remaining).forEach(todoId -> {
                allowed.add(todoId);
                remaining.remove(todoId);
            });
        }
        if (!remaining.isEmpty() && hasManagerRole(scopeType, scopeId, userId)) {
            allowed.addAll(remaining);
        }
        return allowed;
    }

    /** 所属していれば誰でもできる操作か（表の「その他の一般メンバー」の列）。作成者・担当者かを見ずに決まる。 */
    public static boolean isOpenToEveryMember(TodoAction action) {
        return switch (action) {
            case VIEW, PROGRESS, ASSIGN, CREATE -> true;
            case EDIT, DELETE, RESTORE -> false;
        };
    }

    private boolean hasManagerRole(TodoScopeType scopeType, Long scopeId, Long userId) {
        return scopeType == TodoScopeType.PERSONAL
                || scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(userId, scopeId, scopeType.name());
    }
}
