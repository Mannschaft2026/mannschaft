package com.mannschaft.app.search.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.visibility.MembershipBatchQueryService;
import com.mannschaft.app.common.visibility.ScopeKey;
import com.mannschaft.app.common.visibility.UserScopeRoleSnapshot;
import com.mannschaft.app.organization.service.OrganizationQueryService;
import com.mannschaft.app.search.SearchViewer;
import com.mannschaft.app.team.service.TeamQueryService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link SearchViewerResolver} の母集団規則の単体テスト（CMP-261124-0159 PR-S・AC-0159-30/31）。
 *
 * <p>非公開チーム（{@code MEMBERS_AND_ABOVE}）で閲覧者のロールが MEMBER 未満のチームは母集団に入れない。
 * 判定材料はロールの一括解決（{@link MembershipBatchQueryService#snapshotForUser}）が既に積んでいる
 * {@code membersOnlyTeamIds} を使い、追加の問い合わせを発行しない（F00 §20.7）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("SearchViewerResolver: 非公開チームの上限（CMP-261124-0159 PR-S）")
class SearchViewerResolverTest {

    private static final Long USER_ID = 1L;
    private static final Long PRIVATE_TEAM = 10L;
    private static final Long PUBLIC_TEAM = 20L;
    private static final Long ORG = 30L;

    @Mock private AccessControlService accessControlService;
    @Mock private MembershipBatchQueryService membershipBatchQueryService;
    @Mock private TeamQueryService teamQueryService;
    @Mock private OrganizationQueryService organizationQueryService;

    @InjectMocks private SearchViewerResolver resolver;

    private static ScopeKey team(Long id) {
        return new ScopeKey("TEAM", id);
    }

    private void given(String privateTeamRole, String publicTeamRole) {
        when(accessControlService.findAffiliatedScopeIds(USER_ID, "TEAM"))
                .thenReturn(new LinkedHashSet<>(java.util.List.of(PRIVATE_TEAM, PUBLIC_TEAM)));
        when(accessControlService.findAffiliatedScopeIds(USER_ID, "ORGANIZATION")).thenReturn(Set.of(ORG));
        // 実装（MembershipBatchQueryService）と同じく、MEMBER 以上のチームは非公開か問い合わせない（集合に入らない）
        boolean privateQueried = !"MEMBER".equals(privateTeamRole) && !"ADMIN".equals(privateTeamRole)
                && !"DEPUTY_ADMIN".equals(privateTeamRole);
        UserScopeRoleSnapshot snapshot = new UserScopeRoleSnapshot(false,
                Map.of(team(PRIVATE_TEAM), privateTeamRole, team(PUBLIC_TEAM), publicTeamRole,
                        new ScopeKey("ORGANIZATION", ORG), "SUPPORTER"),
                Map.of(), Set.of(), Set.of(), Set.of(), Map.of(), Map.of(),
                privateQueried ? Set.of(PRIVATE_TEAM) : Set.of());
        when(membershipBatchQueryService.snapshotForUser(eq(USER_ID), anySet(), eq(Set.of()))).thenReturn(snapshot);
        when(teamQueryService.findActiveIds(any())).thenReturn(Set.of(PRIVATE_TEAM, PUBLIC_TEAM));
        when(organizationQueryService.findActiveIds(any())).thenReturn(Set.of(ORG));
    }

    @Test
    @DisplayName("AC-0159-30: 非公開チームのサポーターはそのチームを母集団に入れない（公開チーム・組織は残る）")
    void 非公開チームのサポーターは母集団外() {
        given("SUPPORTER", "SUPPORTER");

        SearchViewer viewer = resolver.resolve(USER_ID);

        assertThat(viewer.teamIds()).containsExactly(PUBLIC_TEAM);
        assertThat(viewer.organizationIds()).containsExactly(ORG);
        assertThat(viewer.hasScope("TEAM", PRIVATE_TEAM)).isFalse();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"ADMIN", "DEPUTY_ADMIN", "MEMBER"})
    @DisplayName("AC-0159-31: 非公開チームの正式メンバー以上は従来どおり母集団に入る")
    void 非公開チームの正式メンバー以上は母集団内(String role) {
        given(role, "SUPPORTER");

        SearchViewer viewer = resolver.resolve(USER_ID);

        assertThat(viewer.teamIds()).containsExactly(PRIVATE_TEAM, PUBLIC_TEAM);
        assertThat(viewer.scopes()).anySatisfy(s -> {
            assertThat(s.scopeId()).isEqualTo(PRIVATE_TEAM);
            assertThat(s.roleName()).isEqualTo(role);
        });
    }

    @Test
    @DisplayName("AC-0159-90: 判定はロール一括解決の結果だけで行い、追加の問い合わせを発行しない")
    void 追加の問い合わせを発行しない() {
        given("SUPPORTER", "SUPPORTER");

        resolver.resolve(USER_ID);

        verify(membershipBatchQueryService, times(1)).snapshotForUser(eq(USER_ID), anySet(), eq(Set.of()));
        verify(teamQueryService, times(1)).findActiveIds(any());
        verify(organizationQueryService, times(1)).findActiveIds(any());
        verifyNoMoreInteractions(membershipBatchQueryService, teamQueryService, organizationQueryService);
    }
}
