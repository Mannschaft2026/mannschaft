package com.mannschaft.app.todo.security;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.todo.TodoErrorCode;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.entity.TodoEntity;
import com.mannschaft.app.todo.policy.TodoAccessPolicy;
import com.mannschaft.app.todo.policy.TodoAction;
import com.mannschaft.app.todo.policy.TodoTarget;
import com.mannschaft.app.todo.repository.ProjectRepository;
import com.mannschaft.app.todo.repository.TodoAssigneeRepository;
import com.mannschaft.app.todo.repository.TodoRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * TODO の認可の<b>唯一の窓口</b>（CMP-261230-1248。正本: {@code docs/security/todo_access_policy_design.md}）。
 *
 * <p>最終的な可否 ＝ ①いま所属していて中身を見られる ∧ ②操作の表で○ ∧ ③入口の条件。
 * ①②は {@link TodoAccessPolicy}、③と断り方は {@link TodoEntry} と本クラスが持つ。入口と、TODO を書き換える他機能は
 * {@link #authorize}（1件）・{@link #authorizeScope}（スコープ全体）・{@link #filterAuthorized}（一括）のどれかへ
 * <b>操作の名前だけ</b>を渡し、所属・作成者・担当者を自前で照合しない。</p>
 *
 * <p>断り方: 個人の入口と他機能は {@code TODO_010}（404）。チーム・組織の入口は、別の所の TODO・不存在なら
 * {@code TODO_010}（404。ID の存在を漏らさない）、非所属・権限不足なら {@code COMMON_002}（403）。</p>
 */
@Component
@RequiredArgsConstructor
public class TodoAccessGuard {

    /** 親1件に付けられる子の上限。 */
    private static final int MAX_CHILDREN = 50;
    /** 階層の上限（根が 0 の3階層）。 */
    private static final int MAX_DEPTH = 2;

    private final TodoRepository todoRepository;
    private final TodoAssigneeRepository assigneeRepository;
    private final ProjectRepository projectRepository;
    private final TodoAccessPolicy policy;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * TODO 1件への操作を認可する。
     *
     * @param action 操作の名前
     * @param todoId TODO ID
     * @param entry  入口
     * @param userId 操作する人
     * @return 認可を通った TODO（スコープは実際のもの）
     */
    public AuthorizedTodo authorize(TodoAction action, Long todoId, TodoEntry entry, Long userId) {
        TodoTarget target = findTarget(action, todoId).orElseThrow(TodoAccessGuard::notFound);
        if (!satisfiesEntry(action, target, entry, userId)) {
            throw notFound();
        }
        if (!policy.isAllowed(action, target, userId)) {
            throw entry.kind() == TodoEntry.Kind.SCOPE
                    ? new BusinessException(CommonErrorCode.COMMON_002) : notFound();
        }
        return new AuthorizedTodo(target.todoId(), target.scopeType(), target.scopeId());
    }

    /**
     * 他機能が、自分のエラーで断るために可否だけを知る版（入口の条件は無い）。許されなければ（不存在を含む）空。
     *
     * <p>所属していれば誰でもできる操作（見る・状態や進捗を変える・引き継ぐ）だけを受け付ける。作成者・担当者かで
     * 変わる操作は、各スコープの入口（{@link #authorize}）から行う。</p>
     */
    public Optional<AuthorizedTodo> findAuthorized(TodoAction action, Long todoId, Long userId) {
        if (!TodoAccessPolicy.isOpenToEveryMember(action)) {
            throw new IllegalArgumentException("他機能からは行えない操作: " + action);
        }
        return findTarget(action, todoId)
                .filter(target -> policy.isAllowedInScope(action, target.scopeType(), target.scopeId(), userId))
                .map(target -> new AuthorizedTodo(target.todoId(), target.scopeType(), target.scopeId()));
    }

    /**
     * 対象の TODO が決まっていない操作（一覧・ガント・作成・一括変更の入口）を、スコープに対して認可する。
     * 許されなければ 403（{@code COMMON_002}）。
     */
    public void authorizeScope(TodoAction action, TodoScopeType scopeType, Long scopeId, Long userId) {
        if (!policy.isAllowedInScope(action, scopeType, scopeId, userId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * 一括変更で、指定したスコープの TODO のうち操作を許すものだけを残す。別スコープの TODO も落とす。
     * 照会は件数に比例しない。
     */
    public List<TodoEntity> filterAuthorized(TodoAction action, TodoScopeType scopeType, Long scopeId,
                                             Collection<TodoEntity> todos, Long userId) {
        Set<Long> allowed = policy.filterAllowed(action, scopeType, scopeId,
                todos.stream().map(TodoAccessGuard::toTarget).toList(), userId);
        return todos.stream().filter(todo -> allowed.contains(todo.getId())).toList();
    }

    /** 認可済みの TODO について、管理者・副管理者（個人の TODO は持ち主）か。他人のコメント・共有メモの削除に使う。 */
    public boolean isManager(AuthorizedTodo todo, Long userId) {
        return policy.isManager(todo.scopeType(), todo.scopeId(), userId);
    }

    /** スコープの TODO を見られる人か（ダッシュボードのように、断らずに中身を伏せる画面用）。 */
    public boolean canViewScope(TodoScopeType scopeType, Long scopeId, Long userId) {
        return policy.isAllowedInScope(TodoAction.VIEW, scopeType, scopeId, userId);
    }

    /**
     * 担当者に指定できる人か（作成・追加・引き継ぎの共通の照合）。チーム・組織は<b>有効な正式メンバー</b>
     * （サポーター・ゲスト・脱退者・部外者を除く）、個人の TODO は持ち主本人だけ。照会は人数に比例しない。
     *
     * @param rejection 指定できない人が1人でも居るときに投げるエラー
     */
    public void requireAssignable(TodoScopeType scopeType, Long scopeId, Collection<Long> userIds,
                                  TodoErrorCode rejection) {
        if (!userIds.stream().allMatch(Objects::nonNull)) {
            throw new BusinessException(rejection);
        }
        Set<Long> candidates = new HashSet<>(userIds);
        if (candidates.isEmpty()) {
            return;
        }
        boolean assignable;
        if (scopeType == TodoScopeType.PERSONAL) {
            assignable = candidates.equals(Set.of(scopeId));
        } else if (candidates.size() == 1) {
            assignable = scopeContentAccessGate.isActiveRegularMember(
                    candidates.iterator().next(), scopeId, scopeType.name());
        } else {
            assignable = new HashSet<>(scopeContentAccessGate.listActiveRegularMemberIds(scopeId, scopeType.name()))
                    .containsAll(candidates);
        }
        if (!assignable) {
            throw new BusinessException(rejection);
        }
    }

    /**
     * プロジェクトに指定できるか（作成・更新・他機能からの作成の共通の照合）。同じスコープのプロジェクトだけを許し、
     * 別のスコープのものは、不存在・削除済みと同じ {@code TODO_001}（404）で断る。
     */
    public void requireProject(TodoScopeType scopeType, Long scopeId, Long projectId) {
        projectRepository.findByIdAndDeletedAtIsNull(projectId)
                .filter(project -> project.getScopeType() == scopeType && Objects.equals(project.getScopeId(), scopeId))
                .orElseThrow(() -> new BusinessException(TodoErrorCode.PROJECT_NOT_FOUND));
    }

    /**
     * 新しく作る TODO の親に指定できるか。同じスコープ・同じプロジェクトの TODO だけを許す。別のスコープのものは、
     * 不存在・削除済みと同じ {@code TODO_010}（404）で断る。
     *
     * @return 子になる TODO の階層
     */
    public int requireParent(TodoScopeType scopeType, Long scopeId, Long projectId, Long parentId) {
        return requireParent(scopeType, scopeId, projectId, parentId, 0);
    }

    /**
     * 既にある TODO の親を付け替えられるか。{@link #requireParent(TodoScopeType, Long, Long, Long)} の照合に加え、
     * 自分自身・自分の子孫を親にすることと、子孫ごと動かして階層の上限を超えることを断る。
     *
     * @return 付け替えた後の階層
     */
    public int requireParentFor(TodoEntity todo, Long parentId) {
        List<Long> childIds = todoRepository.findByParentIdAndDeletedAtIsNullOrderByIdAsc(todo.getId()).stream()
                .map(TodoEntity::getId).toList();
        int height = 0;
        if (!childIds.isEmpty()) {
            height = todoRepository.countDescendants(todo.getId()) > childIds.size() ? 2 : 1;
        }
        int depth = requireParent(todo.getScopeType(), todo.getScopeId(), todo.getProjectId(), parentId, height);
        // 孫を親にする指定は、高さ 2 の時点で必ず階層の上限を超えるので、上で断っている
        if (parentId.equals(todo.getId()) || childIds.contains(parentId)) {
            throw new BusinessException(TodoErrorCode.MAX_DEPTH_EXCEEDED);
        }
        return depth;
    }

    private int requireParent(TodoScopeType scopeType, Long scopeId, Long projectId, Long parentId, int height) {
        TodoEntity parent = todoRepository.findByIdAndDeletedAtIsNull(parentId)
                .filter(todo -> todo.getScopeType() == scopeType && Objects.equals(todo.getScopeId(), scopeId))
                .orElseThrow(TodoAccessGuard::notFound);
        int depth = parent.getDepth() + 1;
        if (depth + height > MAX_DEPTH) {
            throw new BusinessException(TodoErrorCode.MAX_DEPTH_EXCEEDED);
        }
        if (!Objects.equals(parent.getProjectId(), projectId)) {
            throw new BusinessException(TodoErrorCode.SCOPE_MISMATCH);
        }
        if (todoRepository.countByParentIdAndDeletedAtIsNull(parentId) >= MAX_CHILDREN) {
            throw new BusinessException(TodoErrorCode.CHILD_LIMIT_EXCEEDED);
        }
        return depth;
    }

    /**
     * 担当している TODO のスコープのうち、いま見られるもの（{@code /my}・インボックス・カレンダー用）。
     * 担当の行は脱退しても残るので、一覧は必ずこれで絞る。照会はスコープの数だけで、TODO の件数に比例しない。
     */
    public ViewableTodoScopes findViewableAssignedScopes(Long userId) {
        Map<TodoScopeType, Set<Long>> viewable = new EnumMap<>(TodoScopeType.class);
        for (TodoRepository.ScopeRef scope : todoRepository.findAssignedScopes(userId)) {
            if (scope.getScopeType() != TodoScopeType.PERSONAL
                    && canViewScope(scope.getScopeType(), scope.getScopeId(), userId)) {
                viewable.computeIfAbsent(scope.getScopeType(), type -> new HashSet<>()).add(scope.getScopeId());
            }
        }
        return new ViewableTodoScopes(userId,
                viewable.getOrDefault(TodoScopeType.TEAM, Set.of()),
                viewable.getOrDefault(TodoScopeType.ORGANIZATION, Set.of()));
    }

    /** 消す・戻すは削除状態を問わずに引く（済んでいるかは業務処理が判定する）。他の操作は未削除だけ。 */
    private Optional<TodoTarget> findTarget(TodoAction action, Long todoId) {
        Optional<TodoEntity> todo = action == TodoAction.DELETE || action == TodoAction.RESTORE
                ? todoRepository.findById(todoId) : todoRepository.findByIdAndDeletedAtIsNull(todoId);
        return todo.map(TodoAccessGuard::toTarget);
    }

    /** 式の③。満たさなければ、どの入口でも 404（他所の TODO の存在を漏らさない）。 */
    private boolean satisfiesEntry(TodoAction action, TodoTarget target, TodoEntry entry, Long userId) {
        return switch (entry.kind()) {
            case SCOPE -> target.scopeType() == entry.scopeType() && Objects.equals(target.scopeId(), entry.scopeId());
            case PERSONAL -> target.scopeType() == TodoScopeType.PERSONAL
                    // 個人の TODO は持ち主だけのものなので、担当の行の有無を問わず②の持ち主の判定に任せる
                    || (action != TodoAction.DELETE && action != TodoAction.RESTORE
                            && assigneeRepository.existsByTodoIdAndUserId(target.todoId(), userId));
        };
    }

    private static TodoTarget toTarget(TodoEntity todo) {
        return new TodoTarget(todo.getId(), todo.getScopeType(), todo.getScopeId(), todo.getCreatedBy());
    }

    private static BusinessException notFound() {
        return new BusinessException(TodoErrorCode.TODO_NOT_FOUND);
    }
}
