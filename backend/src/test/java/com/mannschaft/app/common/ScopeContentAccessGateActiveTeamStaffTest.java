package com.mannschaft.app.common;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link ScopeContentAccessGate#isActiveTeamStaff} の単体テスト（CMP-261206-1753・CMP-261207-0105）。
 *
 * <p>条件は {@link TeamRecipientAccessQuery#findActiveTeamStaff}（一括判定）の 1 か所にあり、単件の判定はそこへ 1 件で
 * 委譲する（候補一覧と定義を共有する）。条件（native クエリ）の真理値表は実 DB の {@code ChartStaffMatrixIT}・{@code ChartStaffMembershipIT}。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ScopeContentAccessGate#isActiveTeamStaff 単体テスト（CMP-261206-1753）")
class ScopeContentAccessGateActiveTeamStaffTest {

    private static final Long USER_ID = 300L;
    private static final Long TEAM_ID = 1L;

    @Mock private AccessControlService accessControlService;
    @Mock private MembersOnlyTeamQuery membersOnlyTeamQuery;
    @Mock private TeamRecipientAccessQuery teamRecipientAccessQuery;

    @InjectMocks private ScopeContentAccessGate gate;

    @Test
    @DisplayName("一括判定が本人を返せば true（1 件で委譲する）")
    void 一括判定に含まれる_true() {
        when(teamRecipientAccessQuery.findActiveTeamStaff(TEAM_ID, List.of(USER_ID))).thenReturn(Set.of(USER_ID));
        assertThat(gate.isActiveTeamStaff(USER_ID, TEAM_ID)).isTrue();
        verify(teamRecipientAccessQuery).findActiveTeamStaff(TEAM_ID, List.of(USER_ID));
    }

    @Test
    @DisplayName("一括判定が本人を返さなければ false")
    void 一括判定に含まれない_false() {
        when(teamRecipientAccessQuery.findActiveTeamStaff(TEAM_ID, List.of(USER_ID))).thenReturn(Set.of());
        assertThat(gate.isActiveTeamStaff(USER_ID, TEAM_ID)).isFalse();
    }

    @Test
    @DisplayName("担当者 ID が null なら照会せずに false")
    void 利用者null_false() {
        assertThat(gate.isActiveTeamStaff(null, TEAM_ID)).isFalse();
        verifyNoInteractions(accessControlService, membersOnlyTeamQuery, teamRecipientAccessQuery);
    }

    @Test
    @DisplayName("チーム ID が null なら照会せずに false")
    void チームnull_false() {
        assertThat(gate.isActiveTeamStaff(USER_ID, null)).isFalse();
        verifyNoInteractions(accessControlService, membersOnlyTeamQuery, teamRecipientAccessQuery);
    }
}
