package com.mannschaft.app.todo.service;

import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.policy.TodoAccessPolicy;
import com.mannschaft.app.todo.policy.TodoAction;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * ダッシュボード用に、TODO を見られるかを答える照会（CMP-261124-0159・CMP-261230-1248）。
 *
 * <p>担当の行は脱退しても残るため、個人ダッシュボードの「自分の TODO」には見られない TODO の題名・期限・件数が混ざりうる。
 * 呼び出し側が表示候補として取得した TODO の ID を受け取り、その同じ行のスコープだけを投影で 1 回引いて、
 * {@link TodoAccessPolicy} でスコープごとに 1 回だけ判定する（件数に比例しない）。状態で引き直さないため、取得の後に
 * 完了へ変わった TODO も除外から漏れない。SYSTEM_ADMIN の免除はしない。</p>
 *
 * <p>Entity をドメイン外へ出さず、ID だけを受け渡す。トランザクションを持たない（読み取りのみ）。
 * クラス名は凍結ストアの照合キー（{@code ScopeActionRequiredFacade} のコンストラクタ署名）に含まれるため変えない。</p>
 */
@Service
@RequiredArgsConstructor
public class TodoTeamContentCapQueryService {

    private final EntityManager entityManager;
    private final TodoAccessPolicy todoAccessPolicy;

    /**
     * 表示候補の TODO のうち、いま見られないものの ID。
     *
     * @param userId           閲覧者（担当者）
     * @param candidateTodoIds 表示候補として取得済みの TODO の ID
     * @return 表示と件数から除くべき TODO の ID（無ければ空）
     */
    public Set<Long> findHiddenTodoIds(Long userId, Collection<Long> candidateTodoIds) {
        if (userId == null || candidateTodoIds == null || candidateTodoIds.isEmpty()) {
            return Set.of();
        }
        List<Long> ids = candidateTodoIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return Set.of();
        }
        List<Object[]> rows = entityManager.createQuery(
                        "SELECT t.id, t.scopeType, t.scopeId FROM TodoEntity t WHERE t.id IN :ids", Object[].class)
                .setParameter("ids", ids)
                .getResultList();
        Map<Scope, Boolean> viewable = new HashMap<>();
        Set<Long> hidden = new LinkedHashSet<>();
        for (Object[] row : rows) {
            Scope scope = new Scope((TodoScopeType) row[1], (Long) row[2]);
            if (!viewable.computeIfAbsent(scope, key -> canView(userId, key.type(), key.id()))) {
                hidden.add((Long) row[0]);
            }
        }
        return hidden;
    }

    /** スコープの TODO を見られる人か（チーム・組織のダッシュボードの TODO ウィジェット用）。 */
    public boolean canViewTodosIn(Long userId, String scopeType, Long scopeId) {
        return canView(userId, TodoScopeType.valueOf(scopeType), scopeId);
    }

    private boolean canView(Long userId, TodoScopeType scopeType, Long scopeId) {
        return todoAccessPolicy.isAllowedInScope(TodoAction.VIEW, scopeType, scopeId, userId);
    }

    private record Scope(TodoScopeType type, Long id) {
    }
}
