package com.mannschaft.app.social.service;

import com.mannschaft.app.auth.service.UserEligibilityQueryService;
import com.mannschaft.app.common.CursorPagedResponse;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.organization.service.OrganizationQueryService;
import com.mannschaft.app.social.dto.FollowListResponse;
import com.mannschaft.app.social.dto.FollowResponse;
import com.mannschaft.app.team.service.TeamFollowTargetQueryService;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 認可、social内ページ読取、公開情報バッチ解決を、それぞれの取引境界で順に実行する。 */
@Component
@RequiredArgsConstructor
public class UserFollowListReader {
    private static final int SELF_MAX_SIZE = 100;
    private static final int OTHER_MAX_SIZE = 50;
    private final FollowService followService;
    private final ExtendedScopeGate extendedScopeGate;
    private final FollowPageQueryService followPageQueryService;
    private final UserEligibilityQueryService userEligibilityQueryService;
    private final NameResolverService nameResolverService;
    private final SocialProfileService socialProfileService;
    private final TeamFollowTargetQueryService teamFollowTargetQueryService;
    private final OrganizationQueryService organizationQueryService;

    public CursorPagedResponse<FollowListResponse> getFollowing(Long userId, int size, String cursor) {
        return read(userId, true, size, SELF_MAX_SIZE, cursor);
    }

    public CursorPagedResponse<FollowListResponse> getFollowers(Long userId, int size, String cursor) {
        return read(userId, false, size, SELF_MAX_SIZE, cursor);
    }

    public CursorPagedResponse<FollowListResponse> getUserFollowing(Long targetUserId, Long requesterId,
            int size, String cursor) {
        followService.checkFollowListAccess(targetUserId, requesterId);
        return read(targetUserId, true, size, OTHER_MAX_SIZE, cursor);
    }

    public CursorPagedResponse<FollowListResponse> getUserFollowers(Long targetUserId, Long requesterId,
            int size, String cursor) {
        followService.checkFollowListAccess(targetUserId, requesterId);
        return read(targetUserId, false, size, OTHER_MAX_SIZE, cursor);
    }

    private CursorPagedResponse<FollowListResponse> read(Long userId, boolean following, int size,
            int maximum, String cursor) {
        CursorPagedResponse<FollowResponse> page = followPageQueryService.list(
                userId, following, extendedScopeGate.isClosed(), size, maximum, cursor);
        List<FollowResponse> rows = page.getData();
        Set<Long> users = userEligibilityQueryService.findEligibleUserIds(ids(rows, following, "USER"));
        Set<Long> teams = teamFollowTargetQueryService.findDisclosableSummaries(ids(rows, following, "TEAM")).keySet();
        Set<Long> orgs = organizationQueryService.findPublicIds(ids(rows, following, "ORGANIZATION"));
        Map<Long, String> userNames = nameResolverService.resolveUserDisplayNames(users);
        Map<Long, String> userAvatars = nameResolverService.resolveUserAvatarUrls(users);
        Map<Long, String> handles = socialProfileService.findActiveHandlesByUserIds(users);
        Map<Long, String> teamNames = nameResolverService.resolveTeamNames(teams);
        Map<Long, String> teamAvatars = nameResolverService.resolveTeamIconUrls(teams);
        Map<Long, String> teamSlugs = nameResolverService.resolveTeamSlugs(teams);
        Map<Long, String> orgNames = nameResolverService.resolveOrganizationNames(orgs);
        Map<Long, String> orgAvatars = nameResolverService.resolveOrganizationIconUrls(orgs);
        Map<Long, String> orgSlugs = nameResolverService.resolveOrganizationSlugs(orgs);
        List<FollowListResponse> data = rows.stream().map(row -> {
            Long id = following ? row.getFollowedId() : row.getFollowerId();
            String type = following ? row.getFollowedType() : row.getFollowerType();
            String name = null;
            String avatar = null;
            String handle = null;
            String slug = null;
            switch (type) {
                case "USER" -> { name = userNames.get(id); avatar = userAvatars.get(id); handle = handles.get(id); }
                case "TEAM" -> { name = teamNames.get(id); avatar = teamAvatars.get(id); slug = teamSlugs.get(id); }
                case "ORGANIZATION" -> { name = orgNames.get(id); avatar = orgAvatars.get(id); slug = orgSlugs.get(id); }
                default -> { /* 未対応型も関係行を残し、中立表示とする。 */ }
            }
            return new FollowListResponse(row.getId(), row.getFollowerType(), row.getFollowerId(),
                    row.getFollowedType(), row.getFollowedId(),
                    row.getCreatedAt().atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant(),
                    name, avatar, handle, slug);
        }).toList();
        return CursorPagedResponse.of(data, page.getMeta());
    }

    private Set<Long> ids(List<FollowResponse> rows, boolean following, String type) {
        return rows.stream().filter(row -> type.equals(following ? row.getFollowedType() : row.getFollowerType()))
                .map(row -> following ? row.getFollowedId() : row.getFollowerId()).collect(Collectors.toSet());
    }
}
