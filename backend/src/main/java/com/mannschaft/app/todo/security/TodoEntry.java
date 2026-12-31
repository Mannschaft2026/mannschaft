package com.mannschaft.app.todo.security;

import com.mannschaft.app.todo.TodoScopeType;

/**
 * TODO に届く入口（{@code docs/security/todo_access_policy_design.md} §2.1 の③と §2.2 の断り方を決める）。
 *
 * <ul>
 *   <li>{@link #of チーム・組織の入口}: その TODO がパスのチーム・組織のものであること。別の所の TODO は 404、
 *       非所属と権限不足は 403。</li>
 *   <li>{@link #personal() 個人の入口}: 自分が担当者（個人の TODO は持ち主）であること。消す・戻すは個人の TODO だけ。
 *       だめなら全て 404。</li>
 * </ul>
 *
 * <p>行動メモなどの他機能には入口の条件が無く、{@link TodoAccessGuard#findAuthorized} を使う。</p>
 */
public record TodoEntry(Kind kind, TodoScopeType scopeType, Long scopeId) {

    /** 入口の種類。 */
    public enum Kind { SCOPE, PERSONAL }

    private static final TodoEntry PERSONAL_ENTRY = new TodoEntry(Kind.PERSONAL, null, null);

    /** 個人の入口（{@code /api/v1/todos}）。 */
    public static TodoEntry personal() {
        return PERSONAL_ENTRY;
    }

    /** チームの入口（{@code /api/v1/teams/{teamId}/todos}）。 */
    public static TodoEntry team(Long teamId) {
        return new TodoEntry(Kind.SCOPE, TodoScopeType.TEAM, teamId);
    }

    /** 組織の入口（{@code /api/v1/organizations/{orgId}/todos}）。 */
    public static TodoEntry organization(Long organizationId) {
        return new TodoEntry(Kind.SCOPE, TodoScopeType.ORGANIZATION, organizationId);
    }

    /** パスのスコープから入口を決める（PERSONAL は個人の入口）。 */
    public static TodoEntry of(TodoScopeType scopeType, Long scopeId) {
        return scopeType == TodoScopeType.PERSONAL ? PERSONAL_ENTRY : new TodoEntry(Kind.SCOPE, scopeType, scopeId);
    }
}
