package com.mannschaft.app.queue.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.queue.QueueScopeType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 順番待ち（F03.7）の<b>中身を返す読み取り</b>の入口（CMP-261124-0159 PR-W2・F00 §20.5.2 queue 行）。
 *
 * <p>チームの公開範囲を中身の閲覧上限とする共通の門 {@link ScopeContentAccessGate} を、Controller の GET 入口から
 * 呼ぶための薄い部品。トランザクションを開かない（{@link QueueAccessGuard} はクラス単位の {@code @Transactional} で、
 * そこへ公開メソッドを足すと membership / role の Repository へ推移的に届く D-3T の新規違反になるため）。</p>
 *
 * <ul>
 *   <li>{@link #requireReadable}: 在籍かつ、非公開チーム（MEMBERS_AND_ABOVE）では正式メンバー以上。拒否は従来の
 *       非所属拒否と同一の 403（COMMON_002）で、部外者と応答が一致する。</li>
 *   <li>{@link #requireAdminReadable}: 従来の ADMIN 要求（{@link QueueAccessGuard#requireScopeAdmin}）に上限を AND する。
 *       在籍を失って user_roles に ADMIN だけ残った利用者も、非公開チームの中身は読めない（同じ 403 COMMON_002）。</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class QueueContentAccessGate {

    private final ScopeContentAccessGate scopeContentAccessGate;
    private final QueueAccessGuard accessGuard;

    /** 中身の読み取り（一般メンバー向けの GET）を要求する。 */
    public void requireReadable(Long userId, Long teamId) {
        scopeContentAccessGate.checkScopeContentAccess(userId, teamId, QueueScopeType.TEAM.name());
    }

    /** 管理者限定の読み取り（全チケット一覧・QR コード一覧）を要求する。ADMIN/DEPUTY_ADMIN に親チーム上限を AND する。 */
    public void requireAdminReadable(Long userId, Long teamId) {
        accessGuard.requireScopeAdmin(QueueScopeType.TEAM, teamId, userId);
        if (scopeContentAccessGate.isBeyondTeamContentCapUnlessSystemAdmin(userId, teamId, QueueScopeType.TEAM.name())) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }
}
