package com.mannschaft.app.ticket.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.ticket.TicketErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 回数券（F08.5）の<b>中身を返す読み取り</b>の入口（CMP-261124-0159 PR-W2・F00 §20.5.2 ticket 行）。
 *
 * <p>チームの公開範囲を中身の閲覧上限とする共通の門 {@link ScopeContentAccessGate} を、Controller の GET 入口から
 * 呼ぶための薄い部品。トランザクションを開かない（{@link TicketAccessGuard} はクラス単位の {@code @Transactional} で、
 * そこへ公開メソッドを足すと membership / role の Repository へ推移的に届く D-3T の新規違反になるため）。</p>
 *
 * <ul>
 *   <li>{@link #requireReadable}: 在籍かつ、非公開チーム（MEMBERS_AND_ABOVE）では正式メンバー以上（商品一覧）。
 *       拒否は従来の非所属拒否と同一の 403（COMMON_002）。</li>
 *   <li>{@link #requireAdminReadable}: 従来の ADMIN 要求（{@link TicketAccessGuard#requireTeamAdmin}）に上限を AND する
 *       （発行一覧・詳細・統計・エクスポート・顧客サマリ・販売停止商品を含む一覧）。在籍を失って user_roles に ADMIN だけ
 *       残った利用者も、非公開チームの中身は読めない（同じ 403 COMMON_002）。</li>
 *   <li>顧客面の自己スコープ read（マイチケット）: 本人のデータだけを返す経路。親チーム上限を越える閲覧者
 *       （非公開チームで正式メンバー以上でない者）には、<b>データを持たない部外者と同一の応答</b>
 *       （一覧・ウィジェットは空、単票は 404 {@code TICKET_002}）を返し、公開範囲で応答が変わって非公開チームと
 *       判別できないようにする（{@link #isBeyondContentCap} / {@link #requireOwnDataReadable}）。</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class TicketContentAccessGate {

    private static final String TEAM = "TEAM";

    private final ScopeContentAccessGate scopeContentAccessGate;
    private final TicketAccessGuard ticketAccessGuard;

    /** 中身の読み取り（一般メンバー向けの GET）を要求する。 */
    public void requireReadable(Long teamId, Long userId) {
        scopeContentAccessGate.checkScopeContentAccess(userId, teamId, TEAM);
    }

    /** 管理者限定の読み取りを要求する。ADMIN/DEPUTY_ADMIN に親チーム上限を AND する。 */
    public void requireAdminReadable(Long teamId, Long userId) {
        ticketAccessGuard.requireTeamAdmin(teamId, userId);
        if (scopeContentAccessGate.isBeyondTeamContentCap(userId, teamId, TEAM)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * 閲覧者が親チーム上限を越えるか（非公開チームで正式メンバー以上でない）。自己スコープの一覧・ウィジェットで、
     * 越える場合に「データを持たない部外者」と同じ空の応答を返すために使う。
     */
    public boolean isBeyondContentCap(Long teamId, Long userId) {
        return scopeContentAccessGate.isBeyondTeamContentCap(userId, teamId, TEAM);
    }

    /**
     * 自己スコープの単票（詳細・QR・領収書）で、親チーム上限を越える閲覧者を「チケットが存在しない」と同一の
     * 404（{@code TICKET_002}）で拒否する（他人のチケットを引いたときの {@link TicketAccessGuard#requireBookOwner} と同じ応答）。
     */
    public void requireOwnDataReadable(Long teamId, Long userId) {
        if (scopeContentAccessGate.isBeyondTeamContentCap(userId, teamId, TEAM)) {
            throw new BusinessException(TicketErrorCode.BOOK_NOT_FOUND);
        }
    }
}
