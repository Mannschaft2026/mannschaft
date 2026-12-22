package com.mannschaft.app.common;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link ScopeContentAccessGate#isActiveRegularTeamMember} の単体テスト（CMP-261205-2114）。
 *
 * <p>カルテの顧客として認める「チームに在籍する有効な正式メンバー」の判定。判定は既存の
 * {@link AccessControlService#getTeamMembershipStates}（在籍中・在籍のアーカイブなし・MEMBER 種別または明示の管理者）と
 * {@link AccessControlService#isActiveUser}（未削除かつ ACTIVE。退会猶予中・凍結・アーカイブ済みを除く）への委譲だけで作る
 * （新しい判定器を作らない）。null は照会せずに false。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ScopeContentAccessGate#isActiveRegularTeamMember 単体テスト（CMP-261205-2114）")
class ScopeContentAccessGateActiveRegularTeamMemberTest {

    private static final Long USER_ID = 200L;
    private static final Long TEAM_ID = 1L;
    private static final AccessControlService.TeamUserKey KEY = new AccessControlService.TeamUserKey(TEAM_ID, USER_ID);

    @Mock private AccessControlService accessControlService;
    @Mock private MembersOnlyTeamQuery membersOnlyTeamQuery;

    @InjectMocks private ScopeContentAccessGate gate;

    private void stateIs(boolean active, boolean regular) {
        given(accessControlService.getTeamMembershipStates(List.of(KEY)))
                .willReturn(Map.of(KEY, new AccessControlService.TeamMembershipState(active, regular)));
    }

    @Test
    @DisplayName("在籍中の正式メンバーで、本人が有効（未削除かつ ACTIVE）なら true（委譲先の結果どおり）")
    void 在籍中かつ有効_true() {
        stateIs(true, true);
        given(accessControlService.isActiveUser(USER_ID)).willReturn(true);

        assertThat(gate.isActiveRegularTeamMember(USER_ID, TEAM_ID)).isTrue();
        verify(accessControlService).getTeamMembershipStates(List.of(KEY));
        verify(accessControlService).isActiveUser(USER_ID);
    }

    @Test
    @DisplayName("在籍中の正式メンバーでも、本人が無効（退会猶予中・凍結・アーカイブ済み）なら false")
    void 本人が無効_false() {
        stateIs(true, true);
        given(accessControlService.isActiveUser(USER_ID)).willReturn(false);

        assertThat(gate.isActiveRegularTeamMember(USER_ID, TEAM_ID)).isFalse();
        verify(accessControlService).isActiveUser(USER_ID);
    }

    @Test
    @DisplayName("在籍が正式メンバー以上でない（SUPPORTER）なら false で、本人の状態は照会しない")
    void サポーター_false() {
        stateIs(true, false);

        assertThat(gate.isActiveRegularTeamMember(USER_ID, TEAM_ID)).isFalse();
        verify(accessControlService).getTeamMembershipStates(List.of(KEY));
        verify(accessControlService, never()).isActiveUser(anyLong());
    }

    @Test
    @DisplayName("在籍が無い（非所属・GUEST・脱退済み・在籍のアーカイブ）なら false")
    void 在籍なし_false() {
        stateIs(false, false);

        assertThat(gate.isActiveRegularTeamMember(USER_ID, TEAM_ID)).isFalse();
        verify(accessControlService).getTeamMembershipStates(List.of(KEY));
        verify(accessControlService, never()).isActiveUser(anyLong());
    }

    @Test
    @DisplayName("委譲先が結果を返さない（空の Map）なら false")
    void 結果なし_false() {
        given(accessControlService.getTeamMembershipStates(List.of(KEY))).willReturn(Map.of());

        assertThat(gate.isActiveRegularTeamMember(USER_ID, TEAM_ID)).isFalse();
        verify(accessControlService).getTeamMembershipStates(List.of(KEY));
    }

    @Test
    @DisplayName("顧客 ID が null（匿名化済みのカルテ）なら照会せずに false")
    void 利用者null_false() {
        assertThat(gate.isActiveRegularTeamMember(null, TEAM_ID)).isFalse();
        verifyNoInteractions(accessControlService, membersOnlyTeamQuery);
    }

    @Test
    @DisplayName("チーム ID が null なら照会せずに false")
    void チームnull_false() {
        assertThat(gate.isActiveRegularTeamMember(USER_ID, null)).isFalse();
        verifyNoInteractions(accessControlService, membersOnlyTeamQuery);
    }
}
