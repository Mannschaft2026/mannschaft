package com.mannschaft.app.circulation.service;

import com.mannschaft.app.circulation.entity.CirculationDocumentEntity;
import com.mannschaft.app.common.ScopeContentAccessGate;

/**
 * 回覧板の下書き（DRAFT）を誰に見せるかの<b>唯一の判定点</b>（CMP-261126-2258 / MC-261201-1917 論点1 (a)）。
 *
 * <p>下書きを見られるのは<b>作成者本人</b>と、その文書のスコープの<b>管理権限者（DEPUTY_ADMIN 以上）</b>。
 * それ以外（一般メンバー・他テナント）には存在しないものとして扱い、呼び出し側は存在しない ID と同一の応答
 * （{@code DOCUMENT_NOT_FOUND} / 404）を返すこと。</p>
 *
 * <p>管理権限の判定は管理操作の認可（{@code checkAdminOrAbove}）と同じ
 * {@code AccessControlService#isAdminOrAbove} に揃える。照会は共通の門 {@link ScopeContentAccessGate#isScopeAdminOrAbove}
 * （同一判定への委譲）を経由する（番人 D-3T）。他人の下書きでない場合は権限照会をしない。</p>
 */
public final class CirculationDraftVisibility {

    private CirculationDraftVisibility() {
    }

    /**
     * 閲覧者が、指定スコープの回覧板の下書きを（作成者でなくても）見られる管理権限者か。
     *
     * <p>一覧は閲覧者×スコープで 1 回だけ呼び、結果をクエリ条件へ渡す（行ごとに呼ばない）。</p>
     *
     * @param accessGate           権限照会（共通の門。{@code null} の構成では管理権限なしとして扱う）
     * @param viewerUserId         閲覧者ユーザー ID（{@code null} = 未認証は管理権限なし）
     * @param scopeType            文書のスコープ種別（TEAM / ORGANIZATION 以外は管理権限なし）
     * @param scopeId              文書のスコープ ID
     * @return DEPUTY_ADMIN 以上なら true
     */
    public static boolean canManageDrafts(ScopeContentAccessGate accessGate, Long viewerUserId,
                                          String scopeType, Long scopeId) {
        if (accessGate == null || viewerUserId == null || scopeId == null
                || !("TEAM".equals(scopeType) || "ORGANIZATION".equals(scopeType))) {
            return false;
        }
        return accessGate.isScopeAdminOrAbove(viewerUserId, scopeId, scopeType);
    }

    /**
     * この閲覧者から見て「存在しない」扱いにすべき下書きか。
     *
     * @param document             対象文書
     * @param viewerUserId         閲覧者ユーザー ID（{@code null} 可。fail-closed で他人の下書き扱い）
     * @param accessGate           権限照会（共通の門）
     * @return 非作成者かつ管理権限なしの下書きなら true
     */
    public static boolean isHidden(CirculationDocumentEntity document, Long viewerUserId,
                                   ScopeContentAccessGate accessGate) {
        return document.isDraftOfOthers(viewerUserId)
                && !canManageDrafts(accessGate, viewerUserId,
                        document.getScopeType(), document.getScopeId());
    }

    /**
     * 管理権限者として他人の下書きを読む場合か（読取 ACL（作成者・受信者）の対象外として扱う）。
     *
     * <p>可視性 Resolver は DRAFT を作成者と SystemAdmin にしか通さないため、管理権限者が下書きの詳細・
     * 受信者・コメント等を読むときは、呼び出し側が読取 ACL の代わりにこの判定で許可する。</p>
     */
    public static boolean isDraftReadAsManager(CirculationDocumentEntity document, Long viewerUserId,
                                               ScopeContentAccessGate accessGate) {
        return document.isDraftOfOthers(viewerUserId)
                && canManageDrafts(accessGate, viewerUserId,
                        document.getScopeType(), document.getScopeId());
    }
}
