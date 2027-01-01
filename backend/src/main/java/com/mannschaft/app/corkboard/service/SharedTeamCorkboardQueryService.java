package com.mannschaft.app.corkboard.service;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.paging.PageRequests;
import com.mannschaft.app.corkboard.dto.SharedTeamCorkboardItemResponse;
import com.mannschaft.app.corkboard.dto.SharedTeamCorkboardPageResponse;
import com.mannschaft.app.membership.service.MembershipService;
import com.mannschaft.app.team.service.TeamService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

/** 所属・閲覧資格とボードを取引外で取りまとめる。 */
@Service
@RequiredArgsConstructor
public class SharedTeamCorkboardQueryService {
    private final MembershipService membershipService;
    private final ScopeContentAccessGate accessGate;
    private final CorkboardService corkboardService;
    private final TeamService teamService;

    public SharedTeamCorkboardPageResponse list(Long userId, int page, int size) {
        var pageable = PageRequests.of(page, size);
        var teamIds = accessGate.filterAccessibleTeamIds(userId, membershipService.getActiveTeamIdsByUser(userId));
        if (teamIds.isEmpty()) {
            return new SharedTeamCorkboardPageResponse(List.of(), page, size, false);
        }
        var slice = corkboardService.listAccessibleTeamBoards(teamIds, pageable);
        var names = teamService.getNamesByIds(slice.getContent().stream()
                .map(board -> board.getScope().scopeId()).distinct().toList());
        var content = slice.getContent().stream()
                .map(board -> new SharedTeamCorkboardItemResponse(board, names.getOrDefault(board.getScope().scopeId(), "")))
                .toList();
        return new SharedTeamCorkboardPageResponse(content, page, size, slice.hasNext());
    }
}
