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
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link ScopeContentAccessGate#isActiveTeamStaff} の単体テスト（CMP-261206-1753）。
 *
 * <p>カルテの担当者として認める「チームの管理者として在籍する有効な利用者」の判定（マスター裁可 (f)）。
 * 次のすべてを満たすときだけ true。どれも {@link AccessControlService} の既存の照会への委譲で作る。</p>
 * <ul>
 *   <li>在籍中（{@code left_at}・{@code archived_at} が NULL）: {@link AccessControlService#getTeamMembershipStates} の active</li>
 *   <li>在籍が MEMBER 種別（SUPPORTER 種別でない）: {@link AccessControlService#isSupporter} が false</li>
 *   <li>本人が有効（未削除かつ ACTIVE）: {@link AccessControlService#isActiveUser}</li>
 *   <li>チームの ADMIN / DEPUTY_ADMIN: {@link AccessControlService#isAdminOrAbove}（TEAM）</li>
 * </ul>
 *
 * <p>委譲先の呼び出し順に依存しないよう、照会のスタブは lenient にして結果だけを見る（真理値表）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ScopeContentAccessGate#isActiveTeamStaff 単体テスト（CMP-261206-1753）")
class ScopeContentAccessGateActiveTeamStaffTest {

    private static final Long USER_ID = 300L;
    private static final Long TEAM_ID = 1L;
    private static final String TEAM = "TEAM";
    private static final AccessControlService.TeamUserKey KEY = new AccessControlService.TeamUserKey(TEAM_ID, USER_ID);

    @Mock private AccessControlService accessControlService;
    @Mock private MembersOnlyTeamQuery membersOnlyTeamQuery;

    @InjectMocks private ScopeContentAccessGate gate;

    /**
     * 委譲先の照会結果を与える。
     *
     * @param inMembership   在籍中（left_at・archived_at が NULL）の在籍行があるか
     * @param supporterKind  在籍が SUPPORTER 種別か
     * @param activeUser     本人が未削除かつ ACTIVE か
     * @param adminOrAbove   チームの ADMIN / DEPUTY_ADMIN（user_roles）を持つか
     */
    private void given(boolean inMembership, boolean supporterKind, boolean activeUser, boolean adminOrAbove) {
        // 在籍の投影では、明示の管理者は SUPPORTER 種別でも regularMemberOrAbove=true になる（2114 の契約）
        lenient().when(accessControlService.getTeamMembershipStates(List.of(KEY)))
                .thenReturn(Map.of(KEY, new AccessControlService.TeamMembershipState(
                        inMembership, inMembership && (!supporterKind || adminOrAbove))));
        lenient().when(accessControlService.isSupporter(USER_ID, TEAM_ID, TEAM)).thenReturn(inMembership && supporterKind);
        lenient().when(accessControlService.isActiveUser(USER_ID)).thenReturn(activeUser);
        // isAdminOrAbove は委譲先の実装でも本人が無効なら false
        lenient().when(accessControlService.isAdminOrAbove(USER_ID, TEAM_ID, TEAM)).thenReturn(adminOrAbove && activeUser);
        lenient().when(accessControlService.isMember(USER_ID, TEAM_ID, TEAM)).thenReturn(inMembership);
    }

    @Test
    @DisplayName("MEMBER 種別で在籍する ADMIN（本人が有効）は true")
    void MEMBER種別のADMIN_true() {
        given(true, false, true, true);
        assertThat(gate.isActiveTeamStaff(USER_ID, TEAM_ID)).isTrue();
    }

    @Test
    @DisplayName("MEMBER 種別で在籍する DEPUTY_ADMIN（MANAGE_CHARTS の有無を問わない）は true（裁可 (a)）")
    void MEMBER種別のDEPUTY_true() {
        // isAdminOrAbove は ADMIN と DEPUTY_ADMIN の両方で true（permission は見ない）
        given(true, false, true, true);
        assertThat(gate.isActiveTeamStaff(USER_ID, TEAM_ID)).isTrue();
    }

    @Test
    @DisplayName("MEMBER 種別で在籍するが管理ロールの無い利用者は false")
    void MEMBER種別でロールなし_false() {
        given(true, false, true, false);
        assertThat(gate.isActiveTeamStaff(USER_ID, TEAM_ID)).isFalse();
    }

    @Test
    @DisplayName("SUPPORTER 種別で在籍し、明示の ADMIN ロールを持つ利用者は false（裁可 (f)）")
    void SUPPORTER種別のADMIN_false() {
        given(true, true, true, true);
        assertThat(gate.isActiveTeamStaff(USER_ID, TEAM_ID)).isFalse();
    }

    @Test
    @DisplayName("SUPPORTER 種別で管理ロールの無い利用者は false")
    void SUPPORTER種別_false() {
        given(true, true, true, false);
        assertThat(gate.isActiveTeamStaff(USER_ID, TEAM_ID)).isFalse();
    }

    @Test
    @DisplayName("在籍がアーカイブされた ADMIN は false（isMember は archived_at を見ないので使わない）")
    void 在籍アーカイブのADMIN_false() {
        given(false, false, true, true);
        // left_at が NULL のアーカイブ在籍は isMember では在籍扱いになる
        lenient().when(accessControlService.isMember(USER_ID, TEAM_ID, TEAM)).thenReturn(true);
        assertThat(gate.isActiveTeamStaff(USER_ID, TEAM_ID)).isFalse();
    }

    @Test
    @DisplayName("脱退済み（left_at あり）で user_roles の ADMIN が残っている利用者は false")
    void 脱退済みのADMIN_false() {
        given(false, false, true, true);
        assertThat(gate.isActiveTeamStaff(USER_ID, TEAM_ID)).isFalse();
    }

    @Test
    @DisplayName("本人が有効でない（退会猶予中・凍結・アーカイブ済み）ADMIN は false")
    void 本人が無効なADMIN_false() {
        given(true, false, false, true);
        assertThat(gate.isActiveTeamStaff(USER_ID, TEAM_ID)).isFalse();
    }

    @Test
    @DisplayName("組織だけの ADMIN（当チームに在籍もチームのロールも無い）は false")
    void 組織だけのADMIN_false() {
        given(false, false, true, false);
        assertThat(gate.isActiveTeamStaff(USER_ID, TEAM_ID)).isFalse();
    }

    @Test
    @DisplayName("在籍が無く user_roles のチーム ADMIN だけがある利用者は false")
    void 在籍なしでロールだけのADMIN_false() {
        given(false, false, true, true);
        assertThat(gate.isActiveTeamStaff(USER_ID, TEAM_ID)).isFalse();
    }

    @Test
    @DisplayName("委譲先が在籍の結果を返さない（空の Map）なら false")
    void 結果なし_false() {
        lenient().when(accessControlService.getTeamMembershipStates(List.of(KEY))).thenReturn(Map.of());
        lenient().when(accessControlService.isActiveUser(USER_ID)).thenReturn(true);
        lenient().when(accessControlService.isAdminOrAbove(USER_ID, TEAM_ID, TEAM)).thenReturn(true);
        assertThat(gate.isActiveTeamStaff(USER_ID, TEAM_ID)).isFalse();
    }

    @Test
    @DisplayName("担当者 ID が null なら照会せずに false")
    void 利用者null_false() {
        assertThat(gate.isActiveTeamStaff(null, TEAM_ID)).isFalse();
        verifyNoInteractions(accessControlService, membersOnlyTeamQuery);
    }

    @Test
    @DisplayName("チーム ID が null なら照会せずに false")
    void チームnull_false() {
        assertThat(gate.isActiveTeamStaff(USER_ID, null)).isFalse();
        verifyNoInteractions(accessControlService, membersOnlyTeamQuery);
    }
}
