package com.mannschaft.app.common;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CMP-261216-0925（マスター裁定 D4）: {@link ScopeContentAccessGate#hasScopeAdminOrEffectivePermission} は
 * ADMIN か「有効権限」（{@link AccessControlService#hasPermission}）だけを見て、既定権限も数える
 * {@link AccessControlService#hasAdminOrPermissionInScope} を使わない。非公開チームでは親チーム上限を AND する。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("CMP-261216-0925: 門の ADMIN か有効権限の照会")
class ScopeContentAccessGateEffectivePermissionTest {

    private static final Long USER = 7L;
    private static final Long TEAM = 501L;
    private static final String PERMISSION = "MANAGE_CONTENT";

    @Mock private AccessControlService accessControlService;
    @Mock private MembersOnlyTeamQuery membersOnlyTeamQuery;

    private ScopeContentAccessGate gate() {
        return new ScopeContentAccessGate(accessControlService, membersOnlyTeamQuery);
    }

    @Test
    @DisplayName("ADMIN は権限を照会せずに真")
    void ADMINは真() {
        when(membersOnlyTeamQuery.findMembersOnlyTeamIds(anyCollection())).thenReturn(Set.of());
        when(accessControlService.isAdmin(USER, TEAM, "TEAM")).thenReturn(true);

        assertThat(gate().hasScopeAdminOrEffectivePermission(USER, TEAM, "TEAM", PERMISSION)).isTrue();
        verify(accessControlService, never()).hasPermission(any(), any(), any(), any());
    }

    @Test
    @DisplayName("ADMIN でなければ有効権限で決まり、既定権限込みの照会は使わない")
    void 有効権限で決まる() {
        when(membersOnlyTeamQuery.findMembersOnlyTeamIds(anyCollection())).thenReturn(Set.of());
        when(accessControlService.hasAdminOrPermissionInScope(USER, TEAM, "TEAM", PERMISSION)).thenReturn(true);
        when(accessControlService.hasPermission(USER, TEAM, "TEAM", PERMISSION)).thenReturn(false);

        assertThat(gate().hasScopeAdminOrEffectivePermission(USER, TEAM, "TEAM", PERMISSION)).isFalse();

        when(accessControlService.hasPermission(USER, TEAM, "TEAM", PERMISSION)).thenReturn(true);
        assertThat(gate().hasScopeAdminOrEffectivePermission(USER, TEAM, "TEAM", PERMISSION)).isTrue();
        verify(accessControlService, never()).hasAdminOrPermissionInScope(any(), any(), any(), any());
    }

    @Test
    @DisplayName("非公開チームで正式メンバー以上でない（ロールだけ残った元管理者）は偽。SYSTEM_ADMIN の免除は照会しない")
    void 親チーム上限を越えれば偽() {
        when(membersOnlyTeamQuery.findMembersOnlyTeamIds(anyCollection())).thenReturn(Set.of(TEAM));
        when(accessControlService.isAdmin(USER, TEAM, "TEAM")).thenReturn(true);
        when(accessControlService.isRegularMemberOrAbove(USER, TEAM, "TEAM")).thenReturn(false);

        assertThat(gate().hasScopeAdminOrEffectivePermission(USER, TEAM, "TEAM", PERMISSION)).isFalse();
        // 新しい書き込みの経路なので SYSTEM_ADMIN を免除しない（docs/security/03 §3.6）。免除の照会をしない
        verify(accessControlService, never()).isSystemAdmin(any());
    }

    @Test
    @DisplayName("利用者・スコープが null なら照会せずに偽")
    void nullは偽() {
        assertThat(gate().hasScopeAdminOrEffectivePermission(null, TEAM, "TEAM", PERMISSION)).isFalse();
        assertThat(gate().hasScopeAdminOrEffectivePermission(USER, null, "TEAM", PERMISSION)).isFalse();
        verify(accessControlService, never()).isAdmin(any(), any(), any());
    }

    @Test
    @DisplayName("CMP-261224-1312: 有効権限の照会は ADMIN であることを権限の代わりにしない")
    void 有効権限の照会はADMINを代わりにしない() {
        when(membersOnlyTeamQuery.findMembersOnlyTeamIds(anyCollection())).thenReturn(Set.of());
        when(accessControlService.isMember(USER, TEAM, "TEAM")).thenReturn(true);
        when(accessControlService.isAdmin(USER, TEAM, "TEAM")).thenReturn(true);
        when(accessControlService.isAdminOrAbove(USER, TEAM, "TEAM")).thenReturn(true);
        when(accessControlService.hasPermission(USER, TEAM, "TEAM", PERMISSION)).thenReturn(false);

        assertThat(gate().hasScopeEffectivePermission(USER, TEAM, "TEAM", PERMISSION)).isFalse();
    }

    @Test
    @DisplayName("CMP-261224-1312: 有効権限の照会は在籍と有効権限の両方があれば真")
    void 有効権限の照会は在籍と権限で真() {
        when(membersOnlyTeamQuery.findMembersOnlyTeamIds(anyCollection())).thenReturn(Set.of());
        when(accessControlService.isMember(USER, TEAM, "TEAM")).thenReturn(true);
        when(accessControlService.hasPermission(USER, TEAM, "TEAM", PERMISSION)).thenReturn(true);

        assertThat(gate().hasScopeEffectivePermission(USER, TEAM, "TEAM", PERMISSION)).isTrue();
    }

    @Test
    @DisplayName("CMP-261224-1312: 有効権限の照会は在籍が無ければ権限があっても偽")
    void 有効権限の照会は在籍が無ければ偽() {
        when(accessControlService.isMember(USER, TEAM, "TEAM")).thenReturn(false);
        when(accessControlService.hasPermission(USER, TEAM, "TEAM", PERMISSION)).thenReturn(true);

        assertThat(gate().hasScopeEffectivePermission(USER, TEAM, "TEAM", PERMISSION)).isFalse();
    }
}
