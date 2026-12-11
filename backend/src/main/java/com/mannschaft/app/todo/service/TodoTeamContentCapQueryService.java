package com.mannschaft.app.todo.service;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.TodoStatus;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 個人ダッシュボードの「自分の TODO」から、親チーム上限で除くべきチーム TODO を判定する照会（CMP-261124-0159・AC-0159-23）。
 *
 * <p>非公開チーム（{@code MEMBERS_AND_ABOVE}）から外された利用者に担当行が残っていると、そのチームの TODO のタイトル・期限・
 * 件数が個人ダッシュボードに出る。本照会は、閲覧者が担当する未完了（OPEN / IN_PROGRESS）のチーム TODO の所属チーム ID だけを
 * 投影で引き、共通の門 {@link ScopeContentAccessGate#findTeamIdsBeyondContentCap} で 1 回だけ判定する。上限を越えるチームが
 * あるときだけ、その TODO の ID と期限だけを投影で引く（本文・Entity を再取得しない。件数・チーム数に比例しない）。
 * 公開側のチーム・個人・組織の TODO は除かない。</p>
 *
 * <p>Entity をドメイン外へ出さず、ID と件数だけを受け渡す。トランザクションを持たない（読み取りのみ）。</p>
 */
@Service
@RequiredArgsConstructor
public class TodoTeamContentCapQueryService {

    private static final List<TodoStatus> INCOMPLETE = List.of(TodoStatus.OPEN, TodoStatus.IN_PROGRESS);

    private final EntityManager entityManager;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /** 除くべき担当 TODO（未完了）の ID と、そのうち期限超過の件数。 */
    public record PersonalTodoExclusion(Set<Long> todoIds, long overdueCount) {

        /** 除くものが無い。 */
        public static final PersonalTodoExclusion NONE = new PersonalTodoExclusion(Set.of(), 0L);
    }

    /**
     * 閲覧者が担当する未完了のチーム TODO のうち、所属チームで親チーム上限を越えるもの。
     *
     * @param userId 閲覧者（担当者）
     * @param today  期限超過の判定日（閲覧者のタイムゾーンの今日）
     * @return 除くべき TODO の ID と、そのうち期限超過の件数
     */
    public PersonalTodoExclusion findPersonalTodoExclusion(Long userId, LocalDate today) {
        if (userId == null) {
            return PersonalTodoExclusion.NONE;
        }
        List<Long> teamIds = entityManager.createQuery("""
                        SELECT DISTINCT t.scopeId FROM TodoEntity t
                        WHERE t.deletedAt IS NULL
                          AND t.scopeType = :team
                          AND t.status IN :statuses
                          AND t.id IN (SELECT ta.todoId FROM TodoAssigneeEntity ta WHERE ta.userId = :userId)
                        """, Long.class)
                .setParameter("team", TodoScopeType.TEAM)
                .setParameter("statuses", INCOMPLETE)
                .setParameter("userId", userId)
                .getResultList();
        if (teamIds.isEmpty()) {
            return PersonalTodoExclusion.NONE;
        }
        // 担当行は現在の在籍を保証しないため、SYSTEM_ADMIN の上限免除をしない区分 (b)（CMP-261124-0159 PR-SA・F00 §20.2 規則 6）
        Set<Long> beyond = scopeContentAccessGate.findTeamIdsBeyondContentCapWithoutExemption(userId, teamIds);
        if (beyond.isEmpty()) {
            return PersonalTodoExclusion.NONE;
        }
        List<Object[]> rows = entityManager.createQuery("""
                        SELECT t.id, t.dueDate FROM TodoEntity t
                        WHERE t.deletedAt IS NULL
                          AND t.scopeType = :team
                          AND t.scopeId IN :teamIds
                          AND t.status IN :statuses
                          AND t.id IN (SELECT ta.todoId FROM TodoAssigneeEntity ta WHERE ta.userId = :userId)
                        """, Object[].class)
                .setParameter("team", TodoScopeType.TEAM)
                .setParameter("teamIds", beyond)
                .setParameter("statuses", INCOMPLETE)
                .setParameter("userId", userId)
                .getResultList();
        Set<Long> ids = new LinkedHashSet<>();
        long overdue = 0;
        for (Object[] row : rows) {
            ids.add((Long) row[0]);
            if (row[1] instanceof LocalDate dueDate && today != null && dueDate.isBefore(today)) {
                overdue++;
            }
        }
        return new PersonalTodoExclusion(ids, overdue);
    }
}
