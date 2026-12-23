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
        assertThat(gate().isBeyondTeamContentCapUnlessSystemAdmin(USER, TEAM, "TEAM")).isFalse();
        // 区分 (b)（本人以外の資格判定・シフト・トークン経路）は免除しない（Codex 指摘の是正）
        assertThat(gate().isBeyondTeamContentCap(USER, TEAM, "TEAM")).isTrue();
        assertThat(gate().canAccessScopeContentWithoutExemption(USER, TEAM, "TEAM")).isFalse();
    }

    @Test
    @DisplayName("横断の管理権限照会は候補チーム数によらず公開範囲の照会を 1 本にまとめる（Codex 指摘 3）")
    void 横断の管理権限照会は上限を一括判定する() {
        java.util.List<Long> teams = java.util.List.of(11L, 12L, 13L, 14L);
        when(accessControlService.findAdminOrAboveScopeIds(USER, "TEAM")).thenReturn(Set.of(11L, 12L, 13L, 14L));
        when(accessControlService.hasAdminOrPermissionInScope(org.mockito.ArgumentMatchers.eq(USER),
                anyLong(), org.mockito.ArgumentMatchers.eq("TEAM"), org.mockito.ArgumentMatchers.eq("MANAGE_SURVEYS")))
                .thenReturn(true);
        when(membersOnlyTeamQuery.findMembersOnlyTeamIds(anyCollection())).thenReturn(Set.of(12L));
        when(accessControlService.getTeamMembershipStates(anyCollection())).thenReturn(Map.of());

        assertThat(gate().filterScopeAdminOrPermissionScopeIds(USER, "TEAM", teams, "MANAGE_SURVEYS"))
                .containsExactly(11L, 13L, 14L);
        verify(membersOnlyTeamQuery, times(1)).findMembersOnlyTeamIds(anyCollection());
        verify(accessControlService, never()).isRegularMemberOrAbove(anyLong(), anyLong(), org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    @DisplayName("PR-Z: 管理者専用の読み取り（checkScopeAdminOrAboveContentAccess）は、管理者ロールを兼ねる SYSTEM_ADMIN に上限を課さない（区分 (a)）")
    void 管理者専用の読み取りはSYSTEM_ADMINを免除する() {
        membersOnly(true);
        when(accessControlService.isAdminOrAbove(USER, TEAM, "TEAM")).thenReturn(true);
        when(accessControlService.getTeamMembershipStates(anyCollection())).thenReturn(Map.of());
        when(accessControlService.isRegularMemberOrAbove(USER, TEAM, "TEAM")).thenReturn(false);
        when(accessControlService.isSystemAdmin(USER)).thenReturn(true);

        // checkAdminOrAbove（user_roles の ADMIN）は通過する前提。SYSTEM_ADMIN は本戦役前どおり読める
        org.assertj.core.api.Assertions.assertThatCode(
                () -> gate().checkScopeAdminOrAboveContentAccess(USER, TEAM, "TEAM")).doesNotThrowAnyException();
        verify(accessControlService).isAdminOrAbove(USER, TEAM, "TEAM");
        verify(accessControlService, never()).checkAdminOrAbove(anyLong(), anyLong(), org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    @DisplayName("PR-Z: 管理者専用の読み取りで、ロールだけが残った元管理者（SYSTEM_ADMIN でない）は部外者と同一の 403 COMMON_002")
    void 管理者専用の読み取りはロールだけの元管理者を拒否する() {
        membersOnly(true);
        when(accessControlService.isAdminOrAbove(USER, TEAM, "TEAM")).thenReturn(true);
        when(accessControlService.getTeamMembershipStates(anyCollection())).thenReturn(Map.of());
        when(accessControlService.isRegularMemberOrAbove(USER, TEAM, "TEAM")).thenReturn(false);
        when(accessControlService.isSystemAdmin(USER)).thenReturn(false);

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> gate().checkScopeAdminOrAboveContentAccess(USER, TEAM, "TEAM"))
                .isInstanceOf(com.mannschaft.app.common.BusinessException.class)
                .extracting(e -> ((com.mannschaft.app.common.BusinessException) e).getErrorCode())
                .isEqualTo(CommonErrorCode.COMMON_002);
    }

    @Test
    @DisplayName("PR-Z: 管理者専用の読み取りで、管理者でない利用者は checkAdminOrAbove と同じ 403 COMMON_002（管理者の照会は 1 回だけ）")
    void 管理者専用の読み取りは非管理者を拒否する() {
        membersOnly(false);
        when(accessControlService.isAdminOrAbove(USER, TEAM, "TEAM")).thenReturn(false);
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> gate().checkScopeAdminOrAboveContentAccess(USER, TEAM, "TEAM"))
                .isInstanceOf(com.mannschaft.app.common.BusinessException.class)
                .extracting(e -> ((com.mannschaft.app.common.BusinessException) e).getErrorCode())
                .isEqualTo(CommonErrorCode.COMMON_002);
        verify(accessControlService, times(1)).isAdminOrAbove(USER, TEAM, "TEAM");
        verify(accessControlService, never()).checkAdminOrAbove(anyLong(), anyLong(), org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    @DisplayName("PR-Z: 管理者専用の読み取りで、公開側のチームでは SYSTEM_ADMIN を照会しない")
    void 管理者専用の読み取りは公開側で照会しない() {
        membersOnly(false);
        when(accessControlService.isAdminOrAbove(USER, TEAM, "TEAM")).thenReturn(true);
        gate().checkScopeAdminOrAboveContentAccess(USER, TEAM, "TEAM");
        verify(accessControlService, never()).isSystemAdmin(anyLong());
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
