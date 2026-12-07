package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.common.SecurityUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * アンケートの専用スレッドを、親アンケートが下書きの間だけ隠すゲート（CMP-261126-2258 / MC-261201-1917 論点1 (a)・論点3）。
 *
 * <p>アンケートが下書きの間に生成された専用スレッド（{@code source_type = 'SURVEY'}）は削除せず残す。ただし
 * 親が下書きの間は、<b>作成者本人と管理権限者</b>（アンケートの下書きを見られる者＝当該スコープの ADMIN /
 * {@code MANAGE_SURVEYS} を持つ DEPUTY_ADMIN）<b>以外</b>に対して一覧・検索・詳細・返信から隠し、
 * 詳細・返信は<b>不在と同一応答</b>にする。親が公開されれば隠す条件が偽になり、自動的に見えるようになる。</p>
 *
 * <p>一覧・検索は Repository の WHERE 句側（{@code BulletinThreadRepository#NOT_HIDDEN_SURVEY_DRAFT_JPQL}）で
 * 除外する。管理権限は {@link #manageScopeIds} でクエリごとに一度だけ解決して渡す（行ごとに判定しない）。
 * 本クラスは単件（詳細・返信・リアクション・既読・添付）の入口用でもある。</p>
 *
 * <p>管理権限の判定はアンケート側の {@code SurveyDraftVisibility} と同じ
 * {@code AccessControlService#hasAdminOrPermissionInScope}（bulletin から survey のクラスは参照しない）。照会は共通の門
 * {@link ScopeContentAccessGate}（同一判定への委譲）を経由し、掲示板の読み取りの {@code @Transactional} 入口から
 * role ドメインの Repository へ推移的に届かないようにする（番人 D-3T）。</p>
 */
@Component
@RequiredArgsConstructor
public class BulletinSurveyDraftGate {

    private static final String SURVEY_SOURCE_TYPE = "SURVEY";

    /** アンケートの管理権限（{@code SurveyDraftVisibility} / {@code SurveyAccessGuard} と同じ permission 名）。 */
    private static final String PERMISSION_MANAGE_SURVEYS = "MANAGE_SURVEYS";

    /** {@code IN} 句を空にしないための番兵（実在しないスコープ ID）。 */
    private static final long NO_SCOPE = -1L;

    /** 未認証の閲覧者を表す ID（実在しない。{@code created_by <> -1} が真になり下書きは隠れる）。 */
    private static final long NO_VIEWER = -1L;

    private final BulletinThreadRepository threadRepository;
    private final ScopeContentAccessGate accessGate;
    /** 先行リリース（A3-5）: スレッド ID 逆引きの裏口（範囲外スコープのスレッド）を閉鎖中に塞ぐ。 */
    private final com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard scopeTypeGuard;

    /** Repository の {@code :viewerId} に渡す値。未認証は実在しない ID にして fail-closed にする。 */
    public static Long viewerParam(Long userId) {
        return userId == null ? NO_VIEWER : userId;
    }

    /**
     * 閲覧者が、単一スコープで「アンケートの下書きを見られる管理権限」（ADMIN / {@code MANAGE_SURVEYS} 保有
     * DEPUTY_ADMIN）を持つかを<b>1 回だけ</b>判定し、一覧クエリの {@code :manageScopeIds} に渡す値を返す。
     * 持たなければ番兵 {@code -1} 1 件（{@code IN ()} を発行しないため）。
     */
    public List<Long> manageScopeIdsOf(Long viewerUserId, ScopeType scopeType, Long scopeId) {
        return manageScopeIdsOf(accessGate, viewerUserId, scopeType, scopeId);
    }

    /** {@link #manageScopeIdsOf(Long, ScopeType, Long)} の static 版（Gate を DI していない呼び出し元用）。 */
    public static List<Long> manageScopeIdsOf(ScopeContentAccessGate accessGate, Long viewerUserId,
                                              ScopeType scopeType, Long scopeId) {
        String type = managedScopeTypeName(scopeType);
        List<Long> ids = new ArrayList<>();
        if (accessGate != null && viewerUserId != null && type != null && scopeId != null
                && accessGate.hasScopeAdminOrPermission(
                        viewerUserId, scopeId, type, PERMISSION_MANAGE_SURVEYS)) {
            ids.add(scopeId);
        }
        return withSentinel(ids);
    }

    /**
     * 閲覧者が、複数スコープのうち管理権限を持つスコープ ID を返す（ダッシュボードの横断集計・横断検索用）。
     * 該当が無ければ番兵 {@code -1} 1 件。
     *
     * <p>候補の数によらず、まず閲覧者の管理系ロール（ADMIN / DEPUTY_ADMIN）のスコープを一括で 1 回引いて候補と突き合わせ、
     * 一般メンバーだけの閲覧者では追加の権限照会をしない（SQL 数が所属スコープ数に依存しない）。管理系ロールを持つ
     * スコープに限り、{@code MANAGE_SURVEYS} の有無を含めてスコープごとに判定する。</p>
     */
    public static List<Long> manageScopeIds(ScopeContentAccessGate accessGate, Long viewerUserId,
                                            ScopeType scopeType, Collection<Long> candidateScopeIds) {
        String type = managedScopeTypeName(scopeType);
        List<Long> ids = new ArrayList<>();
        if (accessGate != null && viewerUserId != null && type != null
                && candidateScopeIds != null && !candidateScopeIds.isEmpty()) {
            Set<Long> adminOrAbove = accessGate.findScopeAdminOrAboveScopeIds(viewerUserId, type);
            for (Long scopeId : candidateScopeIds) {
                if (scopeId != null && adminOrAbove.contains(scopeId) && accessGate
                        .hasScopeAdminOrPermission(viewerUserId, scopeId, type, PERMISSION_MANAGE_SURVEYS)) {
                    ids.add(scopeId);
                }
            }
        }
        return withSentinel(ids);
    }

    private static String managedScopeTypeName(ScopeType scopeType) {
        return scopeType == ScopeType.TEAM ? "TEAM" : scopeType == ScopeType.ORGANIZATION ? "ORGANIZATION" : null;
    }

    private static List<Long> withSentinel(List<Long> ids) {
        if (ids.isEmpty()) {
            ids.add(NO_SCOPE);
        }
        return ids;
    }

    /**
     * スレッド ID だけで引く経路（グローバル詳細・返信・既読・リアクション・添付）は、すべて本クラスの
     * {@code requireVisible} を通る。ここを「スレッド逆引きの唯一の入口」として、閉鎖中は範囲外スコープ
     * （村・大会・委員会）のスレッドを 403 {@code FEATURE_GATE_001} で拒否する（陣 A3-5）。
     */
    private void requireThreadScopeOpen(BulletinThreadEntity thread) {
        if (thread != null) {
            scopeTypeGuard.requireInScope(thread.getScopeType());
        }
    }

    /** 現在の認証ユーザーから見て、親が下書きで隠れるスレッドか。 */
    public boolean isHidden(BulletinThreadEntity thread) {
        return isHidden(thread, SecurityUtils.getCurrentUserIdOrNull());
    }

    /** 指定の閲覧者から見て、親が下書きで隠れるスレッドか。 */
    public boolean isHidden(BulletinThreadEntity thread, Long viewerUserId) {
        if (thread == null || !SURVEY_SOURCE_TYPE.equals(thread.getSourceType()) || thread.getSourceId() == null) {
            return false;
        }
        return isSurveyDraftHidden(thread.getSourceId(), viewerUserId);
    }

    /** 現在の認証ユーザーから隠れるなら、各入口の不在応答（{@code notFound}）を投げる。 */
    public void requireVisible(BulletinThreadEntity thread, ErrorCode notFound) {
        requireThreadScopeOpen(thread);
        if (isHidden(thread)) {
            throw new BusinessException(notFound);
        }
    }

    /** 指定の閲覧者から隠れるなら、各入口の不在応答（{@code notFound}）を投げる。 */
    public void requireVisible(BulletinThreadEntity thread, Long viewerUserId, ErrorCode notFound) {
        requireThreadScopeOpen(thread);
        if (isHidden(thread, viewerUserId)) {
            throw new BusinessException(notFound);
        }
    }

    /**
     * 指定アンケート自体が、閲覧者から見て隠れる下書きか（アンケート専用スレッド取得用）。
     *
     * <p>他人の下書きのときだけ、そのスコープでの管理権限を 1 回判定する（公開済み・本人の下書きは照会しない）。</p>
     */
    public boolean isSurveyDraftHidden(Long surveyId, Long viewerUserId) {
        if (surveyId == null) {
            return false;
        }
        List<Object[]> scope = threadRepository.findOthersDraftSurveyScope(surveyId, viewerParam(viewerUserId));
        if (scope.isEmpty()) {
            return false;
        }
        Object[] row = scope.get(0);
        String scopeType = (String) row[0];
        Long scopeId = (Long) row[1];
        boolean canManage = accessGate != null && viewerUserId != null && scopeId != null
                && ("TEAM".equals(scopeType) || "ORGANIZATION".equals(scopeType))
                && accessGate.hasScopeAdminOrPermission(
                        viewerUserId, scopeId, scopeType, PERMISSION_MANAGE_SURVEYS);
        return !canManage;
    }
}
