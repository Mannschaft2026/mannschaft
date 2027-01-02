package com.mannschaft.app.todo.security;

import com.mannschaft.app.todo.TodoScopeType;

import java.util.Set;

/**
 * 利用者が担当している TODO のうち、いま見られるスコープ（一覧・インボックス・カレンダー用）。
 *
 * @param userId          利用者（個人の TODO は本人のものだけ）
 * @param teamIds         見られるチーム
 * @param organizationIds 見られる組織
 */
public record ViewableTodoScopes(Long userId, Set<Long> teamIds, Set<Long> organizationIds) {

    /** スコープが見られる範囲に入るか。 */
    public boolean contains(TodoScopeType scopeType, Long scopeId) {
        return switch (scopeType) {
            case PERSONAL -> userId.equals(scopeId);
            case TEAM -> teamIds.contains(scopeId);
            case ORGANIZATION -> organizationIds.contains(scopeId);
        };
    }
}
