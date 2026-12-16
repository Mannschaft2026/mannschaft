package com.mannschaft.app.common;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link ScopeContentAccessGate#listActiveTeamStaffIds} の単体テスト（CMP-261207-0105。カルテの担当者候補）。
 *
 * <p>最後の判定は {@link ScopeContentAccessGate#isActiveTeamStaff} そのもの（判定を二重に実装しない）。その前の在籍者・
 * 最強ロールの絞り込みは、ロールが DEPUTY_ADMIN より弱い人だけを落とす。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ScopeContentAccessGate#listActiveTeamStaffIds 単体テスト（CMP-261207-0105）")
class ScopeContentAccessGateTeamStaffListTest {

    private static final Long TEAM_ID = 1L;
    private static final String TEAM = "TEAM";

    @Mock private AccessControlService accessControlService;
    @Mock private MembersOnlyTeamQuery membersOnlyTeamQuery;

    @InjectMocks private ScopeContentAccessGate gate;

    /** 利用者を isActiveTeamStaff が真（または偽）になるよう与える。 */
    private void staff(Long userId, boolean eligible) {
        AccessControlService.TeamUserKey key = new AccessControlService.TeamUserKey(TEAM_ID, userId);
        lenient().when(accessControlService.getTeamMembershipStates(List.of(key)))
                .thenReturn(Map.of(key, new AccessControlService.TeamMembershipState(true, true)));
        lenient().when(accessControlService.isSupporter(userId, TEAM_ID, TEAM)).thenReturn(false);
        lenient().when(accessControlService.isActiveUser(userId)).thenReturn(eligible);
        lenient().when(accessControlService.isAdminOrAbove(userId, TEAM_ID, TEAM)).thenReturn(eligible);
    }

    @Test
    @DisplayName("在籍者のうち、最強ロールが DEPUTY_ADMIN 以上で isActiveTeamStaff が真の人だけを昇順で返す")
    void 候補_isActiveTeamStaffで絞る() {
        when(accessControlService.listActiveMemberIds(TEAM_ID, TEAM)).thenReturn(List.of(30L, 10L, 20L, 40L, 50L, 10L));
        Map<Long, String> roles = new HashMap<>();
        roles.put(10L, "ADMIN");
        roles.put(20L, "DEPUTY_ADMIN");
        roles.put(30L, "ADMIN");       // 判定（凍結など）で落ちる
        roles.put(40L, "MEMBER");      // ロールで落ちる
        roles.put(50L, "SUPPORTER");   // ロールで落ちる
        when(accessControlService.resolveEffectiveRoleNames(List.of(30L, 10L, 20L, 40L, 50L, 10L), TEAM_ID, TEAM))
                .thenReturn(roles);
        staff(10L, true);
        staff(20L, true);
        staff(30L, false);

        assertThat(gate.listActiveTeamStaffIds(TEAM_ID)).containsExactly(10L, 20L);
        // MEMBER・SUPPORTER は個別の判定まで進まない（照会の件数を抑える）
        verify(accessControlService, never()).isAdminOrAbove(eq(40L), anyLong(), eq(TEAM));
        verify(accessControlService, never()).isAdminOrAbove(eq(50L), anyLong(), eq(TEAM));
    }

    @Test
    @DisplayName("在籍者がいなければ空で、ロールを照会しない")
    void 在籍者なし_空() {
        when(accessControlService.listActiveMemberIds(TEAM_ID, TEAM)).thenReturn(List.of());
        assertThat(gate.listActiveTeamStaffIds(TEAM_ID)).isEmpty();
        verify(accessControlService, never()).resolveEffectiveRoleNames(org.mockito.ArgumentMatchers.anyCollection(),
                anyLong(), eq(TEAM));
    }

    @Test
    @DisplayName("チーム ID が null なら照会せずに空")
    void チームnull_空() {
        assertThat(gate.listActiveTeamStaffIds(null)).isEmpty();
        verifyNoInteractions(accessControlService, membersOnlyTeamQuery);
    }
}
