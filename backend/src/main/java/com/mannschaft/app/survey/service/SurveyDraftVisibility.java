package com.mannschaft.app.survey.service;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.survey.entity.SurveyEntity;

/**
 * アンケートの下書き（DRAFT）を誰に見せるかの<b>唯一の判定点</b>（CMP-261126-2258 / MC-261201-1917 論点1 (a)）。
 *
 * <p>下書きを見られるのは<b>作成者本人</b>と、そのアンケートのスコープの<b>管理権限者</b>
 * （ADMIN、または {@code MANAGE_SURVEYS} を持つ DEPUTY_ADMIN）。それ以外（一般メンバー・
 * {@code MANAGE_SURVEYS} を持たない DEPUTY_ADMIN・他テナント）には存在しないものとして扱い、
 * 呼び出し側は存在しない ID と同一の応答（{@code SURVEY_NOT_FOUND} / 404）を返すこと。</p>
 *
 * <p>管理権限の判定は {@link SurveyAccessGuard#hasSurveyAdminPermission} と同じ
 * {@code AccessControlService#hasAdminOrPermissionInScope} に一本化する（権限の継承規則も同じ）。照会は共通の門
 * {@link ScopeContentAccessGate#hasScopeAdminOrPermission}（同一判定への委譲）を経由し、読み取りの {@code @Transactional}
 * 入口から role ドメインの Repository へ推移的に届かないようにする（番人 D-3T）。
 * 他人の下書きでない場合（公開済み・作成者本人）は権限照会をしない。</p>
 */
public final class SurveyDraftVisibility {

    /** CMP-041: ADMIN+ 委任判定に用いる permission 名。 */
    private static final String PERMISSION_MANAGE_SURVEYS = "MANAGE_SURVEYS";

    private SurveyDraftVisibility() {
    }

    /**
     * 閲覧者が、指定スコープのアンケートの下書きを（作成者でなくても）見られる管理権限者か。
     *
     * <p>一覧は閲覧者×スコープで 1 回だけ呼び、結果をクエリ条件へ渡す（行ごとに呼ばない）。</p>
     *
     * @param accessGate           権限照会（共通の門。{@code null} の構成では管理権限なしとして扱う）
     * @param viewerUserId         閲覧者ユーザー ID（{@code null} = 未認証は管理権限なし）
     * @param scopeType            アンケートのスコープ種別（TEAM / ORGANIZATION 以外は管理権限なし）
     * @param scopeId              アンケートのスコープ ID
     * @return 管理権限者なら true
     */
    public static boolean canManageDrafts(ScopeContentAccessGate accessGate, Long viewerUserId,
                                          String scopeType, Long scopeId) {
        if (accessGate == null || viewerUserId == null || scopeId == null
                || !("TEAM".equals(scopeType) || "ORGANIZATION".equals(scopeType))) {
            return false;
        }
        return accessGate.hasScopeAdminOrPermission(
                viewerUserId, scopeId, scopeType, PERMISSION_MANAGE_SURVEYS);
    }

    /**
     * この閲覧者から見て「存在しない」扱いにすべき下書きか。
     *
     * @param survey               対象アンケート
     * @param viewerUserId         閲覧者ユーザー ID（{@code null} 可。fail-closed で他人の下書き扱い）
     * @param accessGate           権限照会（共通の門）
     * @return 非作成者かつ管理権限なしの下書きなら true
     */
    public static boolean isHidden(SurveyEntity survey, Long viewerUserId,
                                   ScopeContentAccessGate accessGate) {
        return survey.isDraftOfOthers(viewerUserId)
                && !canManageDrafts(accessGate, viewerUserId, survey.getScopeType(), survey.getScopeId());
    }
}
