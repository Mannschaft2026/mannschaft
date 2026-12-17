package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.team.service.TeamService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 個人ブログ記事の掲載先（チーム／組織）の門（CMP-261207-0834。旧共有 API の共有先の門の判定を移した。旧 API と旧の門は CMP-261216-1649 で撤去）。
 *
 * <p>掲載先は「実在・ACTIVE・未アーカイブで、作者が正式メンバー以上（MEMBER・DEPUTY_ADMIN・ADMIN）として
 * 在籍するチーム・組織」に限る。不在・論理削除済み・アーカイブ済み・未所属・SUPPORTER のみは区別できない
 * 同一の 404（チーム {@link CmsErrorCode#TEAM_NOT_FOUND}、組織 {@link CmsErrorCode#ORG_NOT_FOUND}）に畳み、
 * 存在オラクルにしない。SYSTEM_ADMIN も特別扱いしない（所属していなければ拒否）。掲載申請の判定順（F06.1:1586-1597）
 * では、入力の検証の次・記事の判定より前に置く。</p>
 *
 * <p><b>なぜ {@code @Transactional} を付けず取引の外で呼ぶのか</b>: 申請の取引から team / organization / role の
 * Repository へ推移的に届くと取引が cms の外へ越境する（D-3T 番人、CLAUDE.md DB 設計の原則 #5）。本部品は取引を持たず、
 * 他ドメインの Service をそれぞれの取引で呼ぶ。拒否の応答は記事の状態に依存しないため、記事の存否のオラクルにもならない。</p>
 */
@Component
@RequiredArgsConstructor
public class BlogPublicationTargetGuard {

    private final TeamService teamService;
    private final OrganizationService organizationService;
    private final AccessControlService accessControlService;

    /**
     * 掲載先を検証する。チーム・組織のちょうど一方の指定は呼び出し側（リクエストの Bean Validation）で保証済み。
     * ここでは単独の掲載先の適否だけを見る（同時指定でも両方を順に判定する）。
     *
     * @param userId         作者（申請者）
     * @param teamId         掲載先チーム（組織なら NULL）
     * @param organizationId 掲載先組織（チームなら NULL）
     * @throws BusinessException 掲載先が不適格（チーム {@code CMS_024}・組織 {@code CMS_025}、404）
     */
    public void assertPublishable(Long userId, Long teamId, Long organizationId) {
        if (teamId != null && !isTeamTargetable(userId, teamId)) {
            throw new BusinessException(CmsErrorCode.TEAM_NOT_FOUND);
        }
        if (organizationId != null && !isOrganizationTargetable(userId, organizationId)) {
            throw new BusinessException(CmsErrorCode.ORG_NOT_FOUND);
        }
    }

    /**
     * 掲載先のチームが実在・ACTIVE・未アーカイブか（所属は問わない）。審査の門が「申請時の掲載先の門と同じ基準」で
     * 掲載先の削除・アーカイブを判定するのに使う。
     */
    public boolean isActiveTeam(Long teamId) {
        try {
            teamService.assertActiveTeamExists(teamId);
        } catch (BusinessException e) {
            return false;
        }
        return !teamService.findTeamSummary(teamId).map(TeamService.TeamSummary::archived).orElse(true);
    }

    /** {@link #isActiveTeam} の組織版。 */
    public boolean isActiveOrganization(Long organizationId) {
        try {
            organizationService.assertActiveOrganizationExists(organizationId);
        } catch (BusinessException e) {
            return false;
        }
        return !organizationService.findOrganizationSummary(organizationId)
                .map(OrganizationService.OrganizationSummary::archived).orElse(true);
    }

    /**
     * 申請者が掲載先に正式メンバー以上として在籍しているか（承認時の所属確認。裁定 Q5=(a)）。
     *
     * @param userId  申請者（強匿名化で NULL なら false）
     * @param team    チームなら true
     * @param scopeId チーム ID または組織 ID
     */
    public boolean isRegularMember(Long userId, boolean team, Long scopeId) {
        return userId != null
                && accessControlService.isRegularMemberOrAbove(userId, scopeId, team ? "TEAM" : "ORGANIZATION");
    }

    private boolean isTeamTargetable(Long userId, Long teamId) {
        return isActiveTeam(teamId) && isRegularMember(userId, true, teamId);
    }

    private boolean isOrganizationTargetable(Long userId, Long organizationId) {
        return isActiveOrganization(organizationId) && isRegularMember(userId, false, organizationId);
    }
}
