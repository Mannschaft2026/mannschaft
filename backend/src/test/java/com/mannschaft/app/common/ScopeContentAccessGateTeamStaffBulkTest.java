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
 * {@link ScopeContentAccessGate#findActiveTeamStaff}・{@link ScopeContentAccessGate#filterActiveMemberKindMembers} の単体テスト
 * （CMP-261216-1048）。どちらも {@link TeamRecipientAccessQuery} へ 1 回で委譲するだけで、判定を門の側に書かない。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ScopeContentAccessGate 担当者・在籍の一括判定（CMP-261216-1048）")
class ScopeContentAccessGateTeamStaffBulkTest {

    private static final Long TEAM_ID = 1L;

    @Mock private AccessControlService accessControlService;
    @Mock private MembersOnlyTeamQuery membersOnlyTeamQuery;
    @Mock private TeamRecipientAccessQuery teamRecipientAccessQuery;

    @InjectMocks private ScopeContentAccessGate gate;

    @Test
    @DisplayName("担当者の一括判定は TeamRecipientAccessQuery#findActiveTeamStaff の結果をそのまま返す")
    void findActiveTeamStaff_delegates() {
        when(teamRecipientAccessQuery.findActiveTeamStaff(TEAM_ID, List.of(1L, 2L))).thenReturn(Set.of(2L));
        assertThat(gate.findActiveTeamStaff(TEAM_ID, List.of(1L, 2L))).containsExactly(2L);
        verify(teamRecipientAccessQuery).findActiveTeamStaff(TEAM_ID, List.of(1L, 2L));
    }

    @Test
    @DisplayName("宛先用の在籍判定は TeamRecipientAccessQuery#findActiveMemberKindMembers の結果をそのまま返す")
    void filterActiveMemberKindMembers_delegates() {
        when(teamRecipientAccessQuery.findActiveMemberKindMembers(TEAM_ID, List.of(1L, 2L))).thenReturn(Set.of(1L));
        assertThat(gate.filterActiveMemberKindMembers(TEAM_ID, List.of(1L, 2L))).containsExactly(1L);
        verify(teamRecipientAccessQuery).findActiveMemberKindMembers(TEAM_ID, List.of(1L, 2L));
    }

    @Test
    @DisplayName("チーム ID が null・利用者が空なら照会せずに空集合")
    void emptyInputs_noQuery() {
        assertThat(gate.findActiveTeamStaff(null, List.of(1L))).isEmpty();
        assertThat(gate.findActiveTeamStaff(TEAM_ID, List.of())).isEmpty();
        assertThat(gate.filterActiveMemberKindMembers(null, List.of(1L))).isEmpty();
        assertThat(gate.filterActiveMemberKindMembers(TEAM_ID, null)).isEmpty();
        verifyNoInteractions(teamRecipientAccessQuery);
    }
}
