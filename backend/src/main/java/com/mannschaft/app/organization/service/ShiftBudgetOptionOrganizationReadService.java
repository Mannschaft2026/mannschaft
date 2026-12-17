package com.mannschaft.app.organization.service;

import com.mannschaft.app.team.service.TeamOrgMembershipQueryService;
import com.mannschaft.app.team.service.TeamService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/** 加盟情報とチーム表示名を所有ドメインの公開サービスから読む。 */
@Service
@RequiredArgsConstructor
public class ShiftBudgetOptionOrganizationReadService {

    private final OrganizationService organizationService;
    private final TeamOrgMembershipQueryService membershipQueryService;
    private final TeamService teamService;

    public void requireActiveOrganization(Long organizationId) {
        organizationService.assertActiveOrganizationExists(organizationId);
    }

    public List<TeamOption> teams(Long organizationId) {
        List<Long> teamIds = membershipQueryService.findActiveTeamGroupAssignments(organizationId).stream()
                .map(assignment -> assignment.teamId())
                .toList();
        Map<Long, String> names = teamService.getNamesByIds(teamIds);
        return teamIds.stream()
                .filter(names::containsKey)
                .map(teamId -> new TeamOption(teamId, names.get(teamId)))
                .toList();
    }

    /** ACTIVE 加盟かつ未アーカイブ・未削除のチームだけを許可する。 */
    public boolean isActiveTeamInOrganization(Long organizationId, Long teamId) {
        return !membershipQueryService.findActiveTeamIdsIn(organizationId, List.of(teamId)).isEmpty();
    }

    public record TeamOption(Long id, String name) {
    }
}
