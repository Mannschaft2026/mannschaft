package com.mannschaft.app.common;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CMP-261124-0159 PR-SA 試練: 門の SYSTEM_ADMIN 規則（F00 §20.2 規則 6）の一元化。
 *
 * <p>従来の在籍確認を通過する SYSTEM_ADMIN には親チーム上限を課さない。SYSTEM_ADMIN の照会は
 * 上限に抵触したときだけ撃つ（上限の対象外の経路で照会を 1 本増やさない）。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("CMP-261124-0159 PR-SA: 門の SYSTEM_ADMIN 規則")
class ScopeContentAccessGateSystemAdminRuleTest {

    private static final Long USER = 7L;
    private static final Long TEAM = 501L;
    private static final Long ORG = 601L;

    @Mock private AccessControlService accessControlService;
    @Mock private MembersOnlyTeamQuery membersOnlyTeamQuery;

    private ScopeContentAccessGate gate() {
        return new ScopeContentAccessGate(accessControlService, membersOnlyTeamQuery);
    }

    private void membersOnly(boolean membersOnly) {
        when(membersOnlyTeamQuery.findMembersOnlyTeamIds(anyCollection()))
                .thenReturn(membersOnly ? Set.of(TEAM) : Set.of());
    }

    @Test
    @DisplayName("組織スコープの配下込み読み取りでは SYSTEM_ADMIN を照会しない（D3 P3）")
    void 組織では照会しない() {
        gate().checkScopeContentAccessOrDescendant(USER, ORG, "ORGANIZATION", true);
        verify(accessControlService).checkMembershipOrDescendant(USER, ORG, "ORGANIZATION", true);
        verify(accessControlService, never()).isSystemAdmin(anyLong());
    }

    @Test
    @DisplayName("公開側のチーム・非公開チームの正式メンバーでは SYSTEM_ADMIN を照会しない")
    void 上限に抵触しなければ照会しない() {
        membersOnly(false);
        when(accessControlService.isMember(USER, TEAM, "TEAM")).thenReturn(true);
        assertThat(gate().canAccessScopeContent(USER, TEAM, "TEAM")).isTrue();
        gate().checkScopeContentAccessOrDescendant(USER, TEAM, "TEAM", true);
        assertThat(gate().isBeyondTeamContentCapUnlessSystemAdmin(USER, TEAM, "TEAM")).isFalse();

        membersOnly(true);
        when(accessControlService.isRegularMemberOrAbove(USER, TEAM, "TEAM")).thenReturn(true);
        assertThat(gate().canAccessScopeContent(USER, TEAM, "TEAM")).isTrue();
        assertThat(gate().isBeyondTeamContentCap(USER, TEAM, "TEAM")).isFalse();
        verify(accessControlService, never()).isSystemAdmin(anyLong());
    }

    @Test
    @DisplayName("在籍確認を通過する SYSTEM_ADMIN（サポーター在籍）には上限を課さない")
    void 在籍するSYSTEM_ADMINは上限の対象外() {
        membersOnly(true);
        when(accessControlService.isMember(USER, TEAM, "TEAM")).thenReturn(true);
        when(accessControlService.isRegularMemberOrAbove(USER, TEAM, "TEAM")).thenReturn(false);
        when(accessControlService.isSystemAdmin(USER)).thenReturn(true);

        assertThat(gate().canAccessScopeContent(USER, TEAM, "TEAM")).isTrue();
        assertThat(gate().isBeyondTeamContentCap(USER, TEAM, "TEAM")).isFalse();
    }

    @Test
    @DisplayName("在籍しない SYSTEM_ADMIN は従来どおり在籍確認で拒否（新たなバイパスを作らない）")
    void 非在籍のSYSTEM_ADMINは拒否() {
        membersOnly(true);
        when(accessControlService.isMember(USER, TEAM, "TEAM")).thenReturn(false);
        when(accessControlService.isSystemAdmin(USER)).thenReturn(true);

        assertThat(gate().canAccessScopeContent(USER, TEAM, "TEAM")).isFalse();
    }

    @Test
    @DisplayName("一括版: SYSTEM_ADMIN は上限越えのチームを返さず、照会は上限越えがあるときだけ 1 本")
    void 一括版() {
        membersOnly(true);
        when(accessControlService.getTeamMembershipStates(anyCollection())).thenReturn(Map.of(
                new AccessControlService.TeamUserKey(TEAM, USER), new AccessControlService.TeamMembershipState(true, false)));
        when(accessControlService.isSystemAdmin(USER)).thenReturn(true);

        assertThat(gate().findTeamIdsBeyondContentCap(USER, List.of(TEAM))).isEmpty();
        assertThat(gate().filterAccessibleTeamIds(USER, List.of(TEAM))).containsExactly(TEAM);
        verify(accessControlService, times(2)).isSystemAdmin(USER);
    }
}
