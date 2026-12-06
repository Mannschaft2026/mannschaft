package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.team.service.TeamService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 個人ブログ記事の共有先（チーム／組織）の門（CMP-261202-1737）。
 *
 * <p>共有先は「実在・ACTIVE・未アーカイブで、作者が正式メンバー以上（MEMBER・DEPUTY_ADMIN・ADMIN）として
 * 在籍するチーム・組織」に限る。不在・論理削除済み・アーカイブ済み・未所属・SUPPORTER のみは区別できない
 * 同一の 404（チーム {@link CmsErrorCode#TEAM_NOT_FOUND}、組織 {@link CmsErrorCode#ORG_NOT_FOUND}）に畳み、
 * 存在オラクルにしない。SYSTEM_ADMIN も特別扱いしない（所属していなければ拒否）。</p>
 *
 * <p><b>なぜ {@code @Transactional} を付けず Controller から先に呼ぶのか</b>: {@link BlogPostShareService} は
 * 取引を持つため、そこから team / organization の Repository へ推移的に届くと取引が cms の外へ越境する
 * （D-3T 番人、CLAUDE.md DB 設計の原則 #5）。{@link BlogScopeAccessGuard} と同じ型で、本部品は取引を持たず、
 * 他ドメインの Service をそれぞれの取引で呼ぶ。拒否の応答は記事の状態に依存しないため、記事の存否の
 * オラクルにもならない。</p>
 */
@Component
@RequiredArgsConstructor
public class BlogShareTargetGuard {

    private final TeamService teamService;
    private final OrganizationService organizationService;
    private final AccessControlService accessControlService;

    /**
     * 共有先を検証する。チーム・組織のちょうど一方の指定は {@code SharePostRequest} の Bean Validation で
     * 保証済み（CMP-261202-1738）。ここでは単独の共有先の適否だけを見る（同時指定分岐は防御として残す）。
     *
     * @throws BusinessException 共有先が不適格（チーム {@code CMS_024}・組織 {@code CMS_025}、404）
     */
    public void assertShareable(Long userId, Long teamId, Long organizationId) {
        if (teamId != null && !isTeamShareable(userId, teamId)) {
            throw new BusinessException(CmsErrorCode.TEAM_NOT_FOUND);
        }
        if (organizationId != null && !isOrganizationShareable(userId, organizationId)) {
            throw new BusinessException(CmsErrorCode.ORG_NOT_FOUND);
        }
    }

    private boolean isTeamShareable(Long userId, Long teamId) {
        try {
            teamService.assertActiveTeamExists(teamId);
        } catch (BusinessException e) {
            return false;
        }
        boolean archived = teamService.findTeamSummary(teamId).map(TeamService.TeamSummary::archived).orElse(true);
        return !archived && accessControlService.isRegularMemberOrAbove(userId, teamId, "TEAM");
    }

    private boolean isOrganizationShareable(Long userId, Long organizationId) {
        try {
            organizationService.assertActiveOrganizationExists(organizationId);
        } catch (BusinessException e) {
            return false;
        }
        boolean archived = organizationService.findOrganizationSummary(organizationId)
                .map(OrganizationService.OrganizationSummary::archived).orElse(true);
        return !archived && accessControlService.isRegularMemberOrAbove(userId, organizationId, "ORGANIZATION");
    }
}
