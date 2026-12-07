package com.mannschaft.app.todo.service;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.entity.TodoEntity;
import com.mannschaft.app.todo.repository.TodoRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 個人ダッシュボードの「自分の TODO」から、親チーム上限で除くべきチーム TODO を判定する照会（CMP-261124-0159・AC-0159-23）。
 *
 * <p>非公開チーム（{@code MEMBERS_AND_ABOVE}）から外された利用者に担当行が残っていると、そのチームの TODO のタイトル・期限・
 * 件数が個人ダッシュボードに出る。本照会は TODO 群の所属チームをまとめて共通の門
 * {@link ScopeContentAccessGate#findTeamIdsBeyondContentCap} で 1 回だけ判定し、上限を越えるチームの TODO の ID を返す
 * （TODO 件数・チーム数に比例しない。公開側のチーム・個人・組織の TODO は除かない）。</p>
 *
 * <p>Entity をドメイン外へ出さず ID だけを受け渡す。トランザクションを持たない（読み取りは Repository 自身の tx）。</p>
 */
@Service
@RequiredArgsConstructor
public class TodoTeamContentCapQueryService {

    private final TodoRepository todoRepository;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 指定 TODO 群のうち、所属チームで閲覧者が親チーム上限を越える TODO の ID。
     *
     * @param userId  閲覧者
     * @param todoIds TODO の ID 群（空なら問い合わせない）
     * @return 除くべき TODO の ID
     */
    public Set<Long> findTodoIdsBeyondTeamContentCap(Long userId, Collection<Long> todoIds) {
        if (todoIds == null || todoIds.isEmpty()) {
            return Set.of();
        }
        List<TodoEntity> todos = todoRepository.findAllById(todoIds);
        Set<Long> teamIds = new LinkedHashSet<>();
        for (TodoEntity todo : todos) {
            if (todo.getScopeType() == TodoScopeType.TEAM && todo.getScopeId() != null) {
                teamIds.add(todo.getScopeId());
            }
        }
        Set<Long> beyond = scopeContentAccessGate.findTeamIdsBeyondContentCap(userId, teamIds);
        if (beyond.isEmpty()) {
            return Set.of();
        }
        Set<Long> excluded = new LinkedHashSet<>();
        for (TodoEntity todo : todos) {
            if (todo.getScopeType() == TodoScopeType.TEAM && beyond.contains(todo.getScopeId())) {
                excluded.add(todo.getId());
            }
        }
        return excluded;
    }
}
