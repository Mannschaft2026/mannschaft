package com.mannschaft.app.safetycheck;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.role.service.RoleService;
import com.mannschaft.app.safetycheck.service.SafetyCheckAudienceResolver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verifyNoInteractions;

/** {@link SafetyCheckAudienceResolver} の単体テスト。実 DB での顔ぶれは {@link SafetyCheckLifecycleContractIT}。 */
@ExtendWith(MockitoExtension.class)
@DisplayName("SafetyCheckAudienceResolver 単体テスト")
class SafetyCheckAudienceResolverTest {

    private static final Long SCOPE_ID = 1L;

    @Mock
    private RoleService roleService;

    @Mock
    private ScopeContentAccessGate scopeContentAccessGate;

    @InjectMocks
    private SafetyCheckAudienceResolver resolver;

    @Test
    @DisplayName("チーム: 母集団のうち在籍中で GUEST でない人だけを昇順で返す")
    void チームの対象者() {
        given(roleService.listScopeRoleHolderIds("TEAM", SCOPE_ID)).willReturn(List.of(5L, 1L, 3L, 4L));
        given(scopeContentAccessGate.filterAccessibleUserIdsInTeam(SCOPE_ID, List.of(5L, 1L, 3L, 4L)))
                .willReturn(Set.of(5L, 1L, 3L));
        given(roleService.getUserIdsByTeamIdAndRoleName(SCOPE_ID, "GUEST")).willReturn(List.of(3L));

        assertThat(resolver.resolveTargetUserIds(SafetyCheckScopeType.TEAM, SCOPE_ID)).containsExactly(1L, 5L);
        // 発動時点に在籍していた 1・3・5・7 のうち、今も対象者で未回答なのは 5 だけ
        LocalDateTime activatedAt = LocalDateTime.of(2026, 12, 25, 9, 0);
        given(roleService.listScopeMemberIdsAt("TEAM", SCOPE_ID, activatedAt)).willReturn(Set.of(1L, 3L, 5L, 7L));
        assertThat(resolver.resolveUnrespondedUserIds(
                SafetyCheckScopeType.TEAM, SCOPE_ID, activatedAt, List.of(1L, 3L, 9L))).containsExactly(5L);
        assertThat(resolver.isGuest(3L, SafetyCheckScopeType.TEAM, SCOPE_ID)).isTrue();
        assertThat(resolver.isGuest(1L, SafetyCheckScopeType.TEAM, SCOPE_ID)).isFalse();
    }

    @Test
    @DisplayName("組織: 組織の在籍判定と組織の GUEST で絞る")
    void 組織の対象者() {
        given(roleService.listScopeRoleHolderIds("ORGANIZATION", SCOPE_ID)).willReturn(List.of(2L, 1L));
        given(scopeContentAccessGate.filterOrganizationMembersWithoutExemption(SCOPE_ID, List.of(2L, 1L)))
                .willReturn(Set.of(2L, 1L));
        given(roleService.getUserIdsByOrganizationIdAndRoleName(SCOPE_ID, "GUEST")).willReturn(List.of(2L));

        assertThat(resolver.resolveTargetUserIds(SafetyCheckScopeType.ORGANIZATION, SCOPE_ID)).containsExactly(1L);
    }

    @Test
    @DisplayName("GROUP は所属を解決できないため対象者なし")
    void グループは対象者なし() {
        assertThat(resolver.resolveTargetUserIds(SafetyCheckScopeType.GROUP, SCOPE_ID)).isEmpty();
        assertThat(resolver.isGuest(1L, SafetyCheckScopeType.GROUP, SCOPE_ID)).isFalse();
        verifyNoInteractions(roleService, scopeContentAccessGate);
    }
}
