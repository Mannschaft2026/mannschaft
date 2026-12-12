package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.team.service.TeamService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * チーム／組織のブログ設定（承認不要設定）の門（CMP-261207-0833。仕様 F06.1 {@code blog_scope_settings}）。
 *
 * <p>設定を取得・変更できるのは<b>スコープ管理者</b>（そのスコープの ADMIN、または {@code MANAGE_CONTENT} を持つ
 * DEPUTY_ADMIN）だけ。判定は {@link AccessControlService#hasAdminOrPermissionInScope}（SYSTEM_ADMIN を特別扱いしない）で、
 * 書込の門（{@code BlogPostViewAccessGuard#canWrite}）・{@link BlogScopeAccessGuard#isScopeManager} と同じ権限
 * （{@link BlogPostViewAccessGuard#MANAGE_CONTENT}）を使う（CMP-261207-0832 と揃える）。
 * 判定の順は次のとおり。</p>
 * <ol>
 *   <li>スコープが無い・論理削除済み・ACTIVE でない → 404（チームは {@link CmsErrorCode#TEAM_NOT_FOUND}、組織は
 *       {@link CmsErrorCode#ORG_NOT_FOUND}）。</li>
 *   <li>スコープ管理者 → 通す。</li>
 *   <li>スコープの中身を見られる所属者（MEMBER・MANAGE_CONTENT の無い DEPUTY_ADMIN 等）→ 403（COMMON_002）。</li>
 *   <li>それ以外（部外者・他テナント・SYSTEM_ADMIN 単独）→ 1. と同じ 404（存在を漏らさない）。</li>
 * </ol>
 *
 * <p><b>なぜ {@code @Transactional} を付けず Controller から先に呼ぶのか</b>: {@link BlogScopeSettingsService} の取引から
 * 他ドメイン（team / organization / role）の Repository へ推移的に届かないようにするため（D-3T）。判定に使う各 Service は
 * それぞれの取引で完結する（{@link BlogScopeAccessGuard} と同じ型）。</p>
 */
@Component
@RequiredArgsConstructor
public class BlogScopeSettingsAccessGuard {

    private final TeamService teamService;
    private final OrganizationService organizationService;
    private final AccessControlService accessControlService;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * チーム（{@code team=true}）または組織のスコープ管理者であることを要求する。
     *
     * @param team    チームなら true、組織なら false
     * @param scopeId パス変数で解決済みの内部 ID
     * @param userId  操作ユーザー
     * @throws BusinessException 不存在・部外者は 404、所属者だが管理者でなければ 403
     */
    public void requireScopeManager(boolean team, Long scopeId, Long userId) {
        String scopeType = team ? "TEAM" : "ORGANIZATION";
        CmsErrorCode notFound = team ? CmsErrorCode.TEAM_NOT_FOUND : CmsErrorCode.ORG_NOT_FOUND;
        try {
            if (team) {
                teamService.assertActiveTeamExists(scopeId);
            } else {
                organizationService.assertActiveOrganizationExists(scopeId);
            }
        } catch (BusinessException e) {
            // 不存在・削除済み・ACTIVE でないの区別を応答に出さない（部外者の 404 とそろえる）
            throw new BusinessException(notFound);
        }
        if (accessControlService.hasAdminOrPermissionInScope(userId, scopeId, scopeType,
                BlogPostViewAccessGuard.MANAGE_CONTENT)) {
            return;
        }
        if (scopeContentAccessGate.canAccessScopeContent(userId, scopeId, scopeType)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        throw new BusinessException(notFound);
    }
}
