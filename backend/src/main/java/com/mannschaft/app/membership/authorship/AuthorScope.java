package com.mannschaft.app.membership.authorship;

import com.mannschaft.app.membership.domain.ScopeType;

/**
 * 投稿者名を判定するスコープ（名無しさん第1弾 CMP-261222-2300）。
 *
 * <p>判定は「書いた物」が置かれたスコープ（チーム・組織）で行う。スコープは行のエンティティから取り、
 * リクエスト値から作らないこと（他テナントでの在籍を効かせないため）。</p>
 *
 * @param type スコープ種別（TEAM / ORGANIZATION）
 * @param id   スコープ ID
 */
public record AuthorScope(ScopeType type, Long id) {

    /**
     * 種別と ID は必須。
     *
     * @throws IllegalArgumentException どちらかが null のとき
     */
    public AuthorScope {
        if (type == null || id == null) {
            throw new IllegalArgumentException("AuthorScope の種別と ID は必須です: type=" + type + ", id=" + id);
        }
    }

    /** チームのスコープを作る。 */
    public static AuthorScope team(Long teamId) {
        return new AuthorScope(ScopeType.TEAM, teamId);
    }

    /** 組織のスコープを作る。 */
    public static AuthorScope organization(Long organizationId) {
        return new AuthorScope(ScopeType.ORGANIZATION, organizationId);
    }
}
