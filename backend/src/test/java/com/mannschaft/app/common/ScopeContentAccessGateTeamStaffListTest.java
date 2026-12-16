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
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link ScopeContentAccessGate#listActiveTeamStaffIds} の単体テスト（CMP-261207-0105。カルテの担当者候補）。
 *
 * <p>在籍者を {@link TeamRecipientAccessQuery#findActiveTeamStaff}（単件の {@link ScopeContentAccessGate#isActiveTeamStaff}
 * と同じ一括判定）に 1 回で渡し、昇順で返す。候補者ごとの照会をしない（N+1 なし）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ScopeContentAccessGate#listActiveTeamStaffIds 単体テスト（CMP-261207-0105）")
class ScopeContentAccessGateTeamStaffListTest {

    private static final Long TEAM_ID = 1L;
    private static final String TEAM = "TEAM";

    @Mock private AccessControlService accessControlService;
    @Mock private MembersOnlyTeamQuery membersOnlyTeamQuery;
    @Mock private TeamRecipientAccessQuery teamRecipientAccessQuery;

    @InjectMocks private ScopeContentAccessGate gate;

    @Test
    @DisplayName("在籍者を一括判定に 1 回で渡し、真の人を昇順で返す")
    void 候補_一括判定で絞る() {
        List<Long> members = List.of(30L, 10L, 20L, 40L);
        when(accessControlService.listActiveMemberIds(TEAM_ID, TEAM)).thenReturn(members);
        when(teamRecipientAccessQuery.findActiveTeamStaff(TEAM_ID, members)).thenReturn(Set.of(20L, 10L));

        assertThat(gate.listActiveTeamStaffIds(TEAM_ID)).containsExactly(10L, 20L);
        verify(teamRecipientAccessQuery, times(1)).findActiveTeamStaff(anyLong(), anyCollection());
    }

    @Test
    @DisplayName("在籍者がいなければ空で、一括判定を呼ばない")
    void 在籍者なし_空() {
        when(accessControlService.listActiveMemberIds(TEAM_ID, TEAM)).thenReturn(List.of());
        assertThat(gate.listActiveTeamStaffIds(TEAM_ID)).isEmpty();
        verify(teamRecipientAccessQuery, never()).findActiveTeamStaff(anyLong(), anyCollection());
    }

    @Test
    @DisplayName("チーム ID が null なら照会せずに空")
    void チームnull_空() {
        assertThat(gate.listActiveTeamStaffIds(null)).isEmpty();
        verifyNoInteractions(accessControlService, membersOnlyTeamQuery, teamRecipientAccessQuery);
    }
}
