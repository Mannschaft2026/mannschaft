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
 * CMP-261224-2206: {@link ScopeContentAccessGate#isScopeAdminOrAboveWithoutExemption}（管理操作の管理者判定・区分 (b)）は
 * {@link AccessControlService#isAdminOrAbove} に親チーム上限を AND し、SYSTEM_ADMIN の免除を要求の種類によらず効かせない
 * （マスター裁定 Q3）。公開側のチーム・TEAM 以外では {@code isAdminOrAbove} と同一。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("CMP-261224-2206: 門の管理操作用の管理者判定（SYSTEM_ADMIN の免除なし）")
class ScopeContentAccessGateAdminWithoutExemptionTest {

    private static final Long USER = 7L;
    private static final Long TEAM = 501L;
    private static final Long ORG = 601L;

    @Mock private AccessControlService accessControlService;
    @Mock private MembersOnlyTeamQuery membersOnlyTeamQuery;

    private ScopeContentAccessGate gate() {
        return new ScopeContentAccessGate(accessControlService, membersOnlyTeamQuery);
    }

    @Test
    @DisplayName("公開側のチーム: 在籍行の無い（user_roles だけの）管理者も真（既存契約）。在籍は照会しない")
    void 公開チームはisAdminOrAboveと同一() {
        when(membersOnlyTeamQuery.findMembersOnlyTeamIds(anyCollection())).thenReturn(Set.of());
        when(accessControlService.isAdminOrAbove(USER, TEAM, "TEAM")).thenReturn(true);

        assertThat(gate().isScopeAdminOrAboveWithoutExemption(USER, TEAM, "TEAM")).isTrue();
        verify(accessControlService, never()).isRegularMemberOrAbove(any(), any(), any());
    }

    @Test
    @DisplayName("組織: 親チーム上限の対象外で isAdminOrAbove と同一（公開範囲も照会しない）")
    void 組織はisAdminOrAboveと同一() {
        when(accessControlService.isAdminOrAbove(USER, ORG, "ORGANIZATION")).thenReturn(true, false);

        assertThat(gate().isScopeAdminOrAboveWithoutExemption(USER, ORG, "ORGANIZATION")).isTrue();
        assertThat(gate().isScopeAdminOrAboveWithoutExemption(USER, ORG, "ORGANIZATION")).isFalse();
        verify(membersOnlyTeamQuery, never()).findMembersOnlyTeamIds(anyCollection());
    }

    @Test
    @DisplayName("管理者でなければ偽（公開範囲・在籍を照会しない）")
    void 管理者でなければ偽() {
        when(accessControlService.isAdminOrAbove(USER, TEAM, "TEAM")).thenReturn(false);

        assertThat(gate().isScopeAdminOrAboveWithoutExemption(USER, TEAM, "TEAM")).isFalse();
        verify(membersOnlyTeamQuery, never()).findMembersOnlyTeamIds(anyCollection());
    }

    @Test
    @DisplayName("非公開チーム: 在籍ありの管理者は真、在籍を失いロールだけ残った元管理者は SYSTEM_ADMIN を兼ねても偽（免除を照会しない）")
    void 非公開チームは在籍が要り免除しない() {
        when(membersOnlyTeamQuery.findMembersOnlyTeamIds(anyCollection())).thenReturn(Set.of(TEAM));
        when(accessControlService.isAdminOrAbove(USER, TEAM, "TEAM")).thenReturn(true);
        when(accessControlService.isSystemAdmin(USER)).thenReturn(true);

        when(accessControlService.isRegularMemberOrAbove(USER, TEAM, "TEAM")).thenReturn(true);
        assertThat(gate().isScopeAdminOrAboveWithoutExemption(USER, TEAM, "TEAM")).isTrue();

        when(accessControlService.isRegularMemberOrAbove(USER, TEAM, "TEAM")).thenReturn(false);
        assertThat(gate().isScopeAdminOrAboveWithoutExemption(USER, TEAM, "TEAM")).isFalse();
        verify(accessControlService, never()).isSystemAdmin(any());
    }

    @Test
    @DisplayName("利用者・スコープが null なら照会せずに偽")
    void nullは偽() {
        assertThat(gate().isScopeAdminOrAboveWithoutExemption(null, TEAM, "TEAM")).isFalse();
        assertThat(gate().isScopeAdminOrAboveWithoutExemption(USER, null, "TEAM")).isFalse();
        verify(accessControlService, never()).isAdminOrAbove(any(), any(), any());
    }
}
