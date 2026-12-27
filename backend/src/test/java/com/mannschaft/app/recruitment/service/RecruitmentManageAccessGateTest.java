package com.mannschaft.app.recruitment.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.annotation.Transactional;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * CMP-261217-1436 試練: 募集管理の門 {@link RecruitmentManageAccessGate} の真理値表。
 *
 * <p>判定式（マスター御裁可 2026-12-27 Q1/Q2/Q7/Q10）: {@code canManage(u, scopeType, s)} ⇔
 * {@code AccessControlService#hasAdminOrPermissionInScope(u, s, scopeType, MANAGE_RECRUITMENTS)}（ADMIN、または
 * 権限グループで MANAGE_RECRUITMENTS を持つ DEPUTY_ADMIN）<b>かつ</b>在籍中（TEAM は
 * {@code ScopeContentAccessGate#filterActiveMemberKindMembers}、ORGANIZATION は
 * {@code ScopeContentAccessGate#filterActiveMemberKindOrganizationMembers}。チームと同じ在籍の基準）。
 * 在籍を失ってロールだけ残った ADMIN・非所属の SYSTEM_ADMIN は管理者として扱わない（SYSTEM_ADMIN の判定を呼ばない）。
 * PERSONAL・GLOBAL は在籍の概念が無いので常に false。門は {@code @Transactional} を持たない（D-3T）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261217-1436 RecruitmentManageAccessGate の真理値表")
class RecruitmentManageAccessGateTest {

    private static final Long USER_ID = 100L;
    private static final Long TEAM_ID = 10L;
    private static final Long ORG_ID = 20L;

    @Mock
    private AccessControlService accessControlService;

    @Mock
    private ScopeContentAccessGate scopeContentAccessGate;

    @InjectMocks
    private RecruitmentManageAccessGate gate;

    @ParameterizedTest(name = "TEAM: ADMIN か権限ありDEPUTY={0} × 在籍中のMEMBER種別={1} → {2}")
    @CsvSource({
            "true,  true,  true",
            "true,  false, false",
            "false, true,  false",
            "false, false, false"
    })
    void チームの真理値表(boolean adminOrPermission, boolean activeMember, boolean expected) {
        lenient().when(accessControlService.hasAdminOrPermissionInScope(USER_ID, TEAM_ID, "TEAM",
                "MANAGE_RECRUITMENTS")).thenReturn(adminOrPermission);
        lenient().when(scopeContentAccessGate.filterActiveMemberKindMembers(TEAM_ID, List.of(USER_ID)))
                .thenReturn(activeMember ? Set.of(USER_ID) : Set.of());

        assertThat(gate.canManage(USER_ID, RecruitmentScopeType.TEAM, TEAM_ID)).isEqualTo(expected);
        verify(accessControlService, never()).isSystemAdmin(anyLong());
    }

    @ParameterizedTest(name = "ORGANIZATION: ADMIN か権限ありDEPUTY={0} × 在籍={1} → {2}")
    @CsvSource({
            "true,  true,  true",
            "true,  false, false",
            "false, true,  false",
            "false, false, false"
    })
    void 組織の真理値表(boolean adminOrPermission, boolean member, boolean expected) {
        lenient().when(accessControlService.hasAdminOrPermissionInScope(USER_ID, ORG_ID, "ORGANIZATION",
                "MANAGE_RECRUITMENTS")).thenReturn(adminOrPermission);
        lenient().when(scopeContentAccessGate.filterActiveMemberKindOrganizationMembers(ORG_ID, List.of(USER_ID)))
                .thenReturn(member ? Set.of(USER_ID) : Set.of());

        assertThat(gate.canManage(USER_ID, RecruitmentScopeType.ORGANIZATION, ORG_ID)).isEqualTo(expected);
        verify(accessControlService, never()).isSystemAdmin(anyLong());
    }

    @ParameterizedTest(name = "{0} は判定せず false")
    @EnumSource(value = RecruitmentScopeType.class, names = {"PERSONAL", "GLOBAL"})
    void 在籍の概念が無いスコープはfalse(RecruitmentScopeType scopeType) {
        assertThat(gate.canManage(USER_ID, scopeType, USER_ID)).isFalse();
        verifyNoInteractions(accessControlService, scopeContentAccessGate);
    }

    @Test
    @DisplayName("null（利用者・スコープ種別・スコープ ID）は照会せず false")
    void nullは拒否() {
        assertThat(gate.canManage(null, RecruitmentScopeType.TEAM, TEAM_ID)).isFalse();
        assertThat(gate.canManage(USER_ID, null, TEAM_ID)).isFalse();
        assertThat(gate.canManage(USER_ID, RecruitmentScopeType.TEAM, null)).isFalse();
        verifyNoInteractions(accessControlService, scopeContentAccessGate);
    }

    @Test
    @DisplayName("権限の判定が偽なら在籍の照会を撃たない（短絡）")
    void 権限が無ければ在籍を照会しない() {
        lenient().when(accessControlService.hasAdminOrPermissionInScope(USER_ID, TEAM_ID, "TEAM",
                "MANAGE_RECRUITMENTS")).thenReturn(false);

        assertThat(gate.canManage(USER_ID, RecruitmentScopeType.TEAM, TEAM_ID)).isFalse();
        verify(scopeContentAccessGate, never()).filterActiveMemberKindMembers(anyLong(), anyCollection());
        verify(scopeContentAccessGate, never()).filterActiveMemberKindOrganizationMembers(anyLong(), anyCollection());
        verify(accessControlService, never()).isMember(anyLong(), anyLong(), anyString());
    }

    @Test
    @DisplayName("CMP-261217-1435: 自分の下書きを見るだけの在籍は、SYSTEM_ADMIN の免除なしの読み取り在籍（SUPPORTER を含み親チーム上限つき）。PERSONAL・null は偽")
    void 自分の下書きを見る在籍() {
        org.mockito.BDDMockito.given(scopeContentAccessGate.canAccessScopeContentWithoutExemption(USER_ID, TEAM_ID, "TEAM"))
                .willReturn(true);
        org.mockito.BDDMockito.given(scopeContentAccessGate.canAccessScopeContentWithoutExemption(USER_ID, ORG_ID,
                "ORGANIZATION")).willReturn(false);

        assertThat(gate.isInScopeForOwnDraft(USER_ID, RecruitmentScopeType.TEAM, TEAM_ID)).isTrue();
        assertThat(gate.isInScopeForOwnDraft(USER_ID, RecruitmentScopeType.ORGANIZATION, ORG_ID)).isFalse();
        assertThat(gate.isInScopeForOwnDraft(USER_ID, RecruitmentScopeType.PERSONAL, USER_ID)).isFalse();
        assertThat(gate.isInScopeForOwnDraft(null, RecruitmentScopeType.TEAM, TEAM_ID)).isFalse();
        verify(accessControlService, never()).isSystemAdmin(anyLong());
    }

    @Test
    @DisplayName("AC-16: 門はクラスにもメソッドにも @Transactional を持たない（D-3T: tx の外で判定する）")
    void トランザクションを持たない() {
        assertThat(RecruitmentManageAccessGate.class.isAnnotationPresent(Transactional.class)).isFalse();
        assertThat(RecruitmentManageAccessGate.class.isAnnotationPresent(
                jakarta.transaction.Transactional.class)).isFalse();
        for (Method m : RecruitmentManageAccessGate.class.getDeclaredMethods()) {
            assertThat(m.isAnnotationPresent(Transactional.class)).as(m.getName()).isFalse();
            assertThat(m.isAnnotationPresent(jakarta.transaction.Transactional.class)).as(m.getName()).isFalse();
        }
        assertThat(Arrays.stream(RecruitmentManageAccessGate.class.getDeclaredFields())
                .filter(f -> !java.lang.reflect.Modifier.isStatic(f.getModifiers()))
                .map(f -> f.getType().getSimpleName()))
                .as("SYSTEM_ADMIN を特別扱いする部品を持たない（AccessControlService と在籍の門だけ）")
                .containsExactlyInAnyOrder("AccessControlService", "ScopeContentAccessGate");
    }
}
