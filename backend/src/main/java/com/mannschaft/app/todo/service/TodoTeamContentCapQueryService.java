package com.mannschaft.app.todo.service;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.todo.TodoScopeType;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 個人ダッシュボードの「自分の TODO」から、親チーム上限で除くべきチーム TODO を判定する照会（CMP-261124-0159・AC-0159-23）。
 *
 * <p>非公開チーム（{@code MEMBERS_AND_ABOVE}）から外された利用者に担当行が残っていると、そのチームの TODO のタイトル・期限・
 * 件数が個人ダッシュボードに出る。本照会は、呼び出し側が表示候補として取得した TODO の ID を受け取り、その同じ行の所属チーム ID
 * だけを投影で 1 回引いて、共通の門 {@link ScopeContentAccessGate#findTeamIdsBeyondContentCapWithoutExemption}（SYSTEM_ADMIN の免除なしの区分 (b)）で 1 回だけ判定する
 * （件数・チーム数に比例しない）。状態（未完了か）で引き直さないため、取得の後に完了へ変わった TODO も除外から漏れない。
 * 公開側のチーム・個人・組織の TODO は除かない。</p>
 *
 * <p>Entity をドメイン外へ出さず、ID だけを受け渡す。トランザクションを持たない（読み取りのみ）。</p>
 */
@Service
@RequiredArgsConstructor
public class TodoTeamContentCapQueryService {

    private final EntityManager entityManager;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 表示候補の TODO のうち、所属チームで親チーム上限を越えるものの ID。
     *
     * @param userId           閲覧者（担当者）
     * @param candidateTodoIds 表示候補として取得済みの TODO の ID
     * @return 表示と件数から除くべき TODO の ID（無ければ空）
     */
    public Set<Long> findTodoIdsBeyondTeamContentCap(Long userId, Collection<Long> candidateTodoIds) {
        if (userId == null || candidateTodoIds == null || candidateTodoIds.isEmpty()) {
            return Set.of();
        }
        List<Long> ids = candidateTodoIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return Set.of();
        }
        List<Object[]> rows = entityManager.createQuery("""
                        SELECT t.id, t.scopeId FROM TodoEntity t
                        WHERE t.id IN :ids
                          AND t.scopeType = :team
                        """, Object[].class)
                .setParameter("ids", ids)
                .setParameter("team", TodoScopeType.TEAM)
                .getResultList();
        if (rows.isEmpty()) {
            return Set.of();
        }
        // 担当行は現在の在籍を保証しないため、SYSTEM_ADMIN の上限免除をしない区分 (b)（CMP-261124-0159 PR-SA・F00 §20.2 規則 6）
        Set<Long> beyond = scopeContentAccessGate.findTeamIdsBeyondContentCapWithoutExemption(
                userId, rows.stream().map(row -> (Long) row[1]).toList());
        if (beyond.isEmpty()) {
            return Set.of();
        }
        Set<Long> excluded = new LinkedHashSet<>();
        for (Object[] row : rows) {
            if (beyond.contains((Long) row[1])) {
                excluded.add((Long) row[0]);
            }
        }
        return excluded;
    }
}
