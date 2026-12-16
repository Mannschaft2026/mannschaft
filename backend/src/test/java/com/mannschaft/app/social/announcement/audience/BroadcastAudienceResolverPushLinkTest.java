package com.mannschaft.app.social.announcement.audience;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.membership.service.MembershipStatsQueryService;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.organization.teamgroup.service.OrgTeamGroupService;
import com.mannschaft.app.social.announcement.AnnouncementChannel;
import com.mannschaft.app.social.announcement.AnnouncementRangeTemplateRepository;
import com.mannschaft.app.team.service.TeamOrgMembershipQueryService;
import com.mannschaft.app.team.service.TeamService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * CMP-261206-0224: 宛先を絞った組織のアンケート告知の push の遷移先に使う組織の slug を、
 * 告知のトランザクションの外（{@link BroadcastAudienceResolver#resolveForBroadcast}）で organization ドメインの
 * 公開 Service から解決して運ぶ（social の {@code MANDATORY} tx から他ドメインの Repository へ届かせない。D-3T）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("BroadcastAudienceResolver push の遷移先に使う組織 slug（CMP-261206-0224）")
class BroadcastAudienceResolverPushLinkTest {

    private static final Long USER_ID = 1L;
    private static final Long ORG_ID = 4L;

    @Mock private AccessControlService accessControlService;
    @Mock private TeamOrgMembershipQueryService membershipQueryService;
    @Mock private OrgTeamGroupService orgTeamGroupService;
    @Mock private TeamService teamService;
    @Mock private MembershipStatsQueryService membershipStatsQueryService;
    @Mock private AnnouncementRangeTemplateRepository templateRepository;
    @Mock private OrganizationService organizationService;
    @Mock private com.mannschaft.app.common.ScopeContentAccessGate scopeContentAccessGate;


    @InjectMocks
    private BroadcastAudienceResolver resolver;

    /** CMP-261124-0159 PR-Z: 送信者の在籍確認は門へ委譲する（checkMembership と同一の判定）。 */
    @org.junit.jupiter.api.BeforeEach
    void delegateGate() {
        com.mannschaft.app.support.test.ScopeContentAccessGateDelegation.delegateTo(scopeContentAccessGate, accessControlService);
    }

    private static BroadcastAudienceSpec teams(List<String> slugs) {
        return new BroadcastAudienceSpec(slugs, null, null, null, null, "MEMBERS_AND_ABOVE");
    }

    private void givenOneActiveTeam() {
        given(teamService.findActiveTeamIdsBySlugs(List.of("fc-u-18"))).willReturn(Map.of("fc-u-18", 1L));
        given(membershipQueryService.findActiveTeamIdsIn(ORG_ID, List.of(1L))).willReturn(List.of(1L));
    }

    @Test
    @DisplayName("push を出す告知では組織の slug を解決して運ぶ")
    void pushありはslugを運ぶ() {
        givenOneActiveTeam();
        given(accessControlService.isSystemAdmin(USER_ID)).willReturn(true);
        given(organizationService.getSlugById(ORG_ID)).willReturn("s-c6151c64");

        ResolvedBroadcastAudience resolved = resolver.resolveForBroadcast(
                USER_ID, "ORGANIZATION", ORG_ID, teams(List.of("fc-u-18")), AnnouncementChannel.SURVEY);

        assertThat(resolved.pushEnabled()).isTrue();
        assertThat(resolved.pushScopeSlug()).isEqualTo("s-c6151c64");
    }

    @Test
    @DisplayName("組織の slug を解決できなければ null（内部 ID で代用しない）")
    void slug不明はnull() {
        givenOneActiveTeam();
        given(accessControlService.isSystemAdmin(USER_ID)).willReturn(true);
        given(organizationService.getSlugById(ORG_ID)).willReturn(null);

        ResolvedBroadcastAudience resolved = resolver.resolveForBroadcast(
                USER_ID, "ORGANIZATION", ORG_ID, teams(List.of("fc-u-18")), AnnouncementChannel.SURVEY);

        assertThat(resolved.pushEnabled()).isTrue();
        assertThat(resolved.pushScopeSlug()).isNull();
    }

    @Test
    @DisplayName("push を出さない告知では slug を引かない")
    void pushなしはslugを引かない() {
        givenOneActiveTeam();

        ResolvedBroadcastAudience resolved = resolver.resolveForBroadcast(
                USER_ID, "ORGANIZATION", ORG_ID, teams(List.of("fc-u-18")), AnnouncementChannel.BULLETIN_THREAD);

        assertThat(resolved.pushEnabled()).isFalse();
        assertThat(resolved.pushScopeSlug()).isNull();
        verifyNoInteractions(organizationService);
    }
}
