package com.mannschaft.app.knowledgebase.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.knowledgebase.PageAccessLevel;
import com.mannschaft.app.knowledgebase.PageStatus;
import com.mannschaft.app.knowledgebase.entity.KbPageEntity;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * ナレッジベースの認可。ページを見せてよいかの規則は {@link #isVisible} だけに置き、一覧・詳細・検索・版・お気に入りの
 * すべてがこれを使う。
 */
@Component
@RequiredArgsConstructor
public class KbAccessGuard {

    private final ScopeContentAccessGate scopeContentAccessGate;
    private final AccessControlService accessControlService;

    /**
     * 閲覧を要求する（在籍と親チームの公開範囲。違反は 403 COMMON_002）。
     *
     * @return 閲覧者がスコープの ADMIN / DEPUTY_ADMIN なら true
     */
    public boolean requireReader(Long userId, Long scopeId, String scopeType) {
        scopeContentAccessGate.checkScopeContentAccess(userId, scopeId, scopeType);
        return scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(userId, scopeId, scopeType);
    }

    /**
     * 管理操作を要求する（違反は 403 COMMON_002）。管理者判定はロールの行しか見ないため、在籍を先に確かめる
     * （在籍を失いロールだけが残った元管理者を通さない）。
     */
    public void requireAdmin(Long userId, Long scopeId, String scopeType) {
        scopeContentAccessGate.checkMembershipForWrite(userId, scopeId, scopeType);
        accessControlService.checkAdminOrAbove(userId, scopeId, scopeType);
    }

    /** 自分のブックマークの登録・解除を要求する（在籍だけを見る。違反は 403 COMMON_002）。 */
    public void requireMember(Long userId, Long scopeId, String scopeType) {
        scopeContentAccessGate.checkMembershipForWrite(userId, scopeId, scopeType);
    }

    /**
     * ページを見せてよいか。管理者はすべて、それ以外は公開済みかつ {@link PageAccessLevel#ALL_MEMBERS} だけ
     * （{@code CUSTOM} は個別許可が未実装なので {@code ADMIN_ONLY} と同じ扱い）。
     */
    static boolean isVisible(KbPageEntity page, boolean admin) {
        return admin || (page.getStatus() == PageStatus.PUBLISHED
                && page.getAccessLevel() == PageAccessLevel.ALL_MEMBERS);
    }
}
