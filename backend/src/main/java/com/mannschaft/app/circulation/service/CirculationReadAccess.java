package com.mannschaft.app.circulation.service;

import com.mannschaft.app.circulation.entity.CirculationDocumentEntity;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;

import java.util.Objects;

/**
 * 回覧文書を「読める」かの<b>唯一の定義</b>（CMP-261206-0222・2026-12-06 マスター裁可）。
 *
 * <p>読めるのは、<b>スコープの中身を読める</b>（{@link #canReadScope}）うえで、文書単位の条件（{@link #canRead}）の
 * いずれかを満たす者。</p>
 *
 * <p><b>スコープの中身を読める</b>: SYSTEM_ADMIN、またはスコープの在籍者（組織は配下チームの所属者・サポーターを含む）で、
 * 非公開チームの MEMBER 未満でない（親チーム上限 {@link ScopeContentAccessGate#isBeyondTeamContentCap}）こと。
 * あて先でも退団者・非公開チームのサポーターは読めない。スコープ単位の判定なので、一覧では入口で 1 回だけ評価する
 * （読めなければ一覧そのものを拒否）。判定は他ドメインの照会を伴うため、{@code @Transactional} の外
 * （{@link CirculationScopeAccessGuard}・Controller）で行う（番人 D-3T）。</p>
 *
 * <p><b>文書単位</b>（{@link #canRead}）:</p>
 * <ol>
 *   <li>文書のスコープの<b>管理権限者</b>（ADMIN / DEPUTY_ADMIN。{@link CirculationDraftVisibility#canManageDrafts}）。
 *       あて先でなくても、下書きを含む全状態を読める</li>
 *   <li><b>作成者</b>本人（下書きを含む）</li>
 *   <li>下書き以外で、<b>あて先</b>（{@code circulation_recipients} に登録された者）または SYSTEM_ADMIN
 *       （可視性基盤 {@link com.mannschaft.app.circulation.visibility.CirculationDocumentVisibilityResolver} の判定）</li>
 * </ol>
 *
 * <p>一覧（{@code CirculationDocumentRepository#findReadableByScope} ほか）の WHERE 句は、この定義を SQL に写したもので、
 * 管理権限は {@link #canManage}、SYSTEM_ADMIN は同じ照会を閲覧者×スコープで 1 回だけ評価してクエリへ渡す。
 * 詳細・受信者一覧・コメント（一覧・投稿）・添付一覧は {@link #canRead} で判定し、読めない相手には
 * その EP の「存在しない ID」と同一の応答を返す（呼び出し側の責務）。</p>
 *
 * <p>押印は読取とは別の規則（当該文書のあて先本人のみ。{@link CirculationAccessGuard#requireRecipientSelf}）で、
 * 管理権限者でも読めることは押印できる根拠にならない。</p>
 */
public final class CirculationReadAccess {

    private CirculationReadAccess() {
    }

    /**
     * 閲覧者がスコープの中身を読めるか（スコープ単位の閲覧要件。一覧・詳細・付随 API で共通）。
     *
     * <p>可視性基盤（{@code CirculationDocumentVisibilityResolver}）の親チーム上限と同じ規則を、文書を引かずに
     * スコープ単位で評価する。これにより、一覧（SQL）と詳細（可視性基盤）で上限の効き方が食い違わない。</p>
     */
    public static boolean canReadScope(AccessControlService accessControlService, ScopeContentAccessGate accessGate,
                                       Long viewerUserId, String scopeType, Long scopeId) {
        if (viewerUserId == null || scopeId == null) {
            return false;
        }
        if (accessControlService.isSystemAdmin(viewerUserId)) {
            return true;
        }
        return accessControlService.isMemberOrDescendant(viewerUserId, scopeId, scopeType, true)
                && !accessGate.isBeyondTeamContentCap(viewerUserId, scopeId, scopeType);
    }

    /**
     * 閲覧者が、指定スコープの回覧文書をあて先でなくても読める管理権限者（ADMIN / DEPUTY_ADMIN）か。
     * 一覧のクエリ条件に渡すときは、閲覧者×スコープで 1 回だけ呼ぶ。
     */
    public static boolean canManage(ScopeContentAccessGate accessGate, Long viewerUserId,
                                    String scopeType, Long scopeId) {
        return CirculationDraftVisibility.canManageDrafts(accessGate, viewerUserId, scopeType, scopeId);
    }

    /**
     * 閲覧者がこの文書を読めるか（文書単位の条件。一覧の WHERE 句と同一）。スコープ単位の要件
     * （{@link #canReadScope}）は呼び出し側の入口（{@link CirculationScopeAccessGuard}）で満たしていること。
     *
     * @param document     対象文書（{@code null} は読めない）
     * @param viewerUserId 閲覧者（{@code null} = 未認証は読めない）
     * @param accessGate   管理権限の照会（共通の門）
     * @param checker      可視性基盤（作成者・あて先・SYSTEM_ADMIN の判定）
     * @return 読めるなら true
     */
    public static boolean canRead(CirculationDocumentEntity document, Long viewerUserId,
                                  ScopeContentAccessGate accessGate, ContentVisibilityChecker checker) {
        if (document == null || viewerUserId == null) {
            return false;
        }
        if (canManage(accessGate, viewerUserId, document.getScopeType(), document.getScopeId())) {
            return true;
        }
        if (document.isDraftOfOthers(viewerUserId)) {
            return false;
        }
        return Objects.requireNonNull(checker, "ContentVisibilityChecker")
                .canView(ReferenceType.CIRCULATION_DOCUMENT, document.getId(), viewerUserId);
    }
}
