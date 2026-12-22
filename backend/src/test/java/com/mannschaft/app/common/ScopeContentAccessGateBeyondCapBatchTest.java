package com.mannschaft.app.common;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CMP-261124-0159 PR-D4: 共通の門の一括版 {@link ScopeContentAccessGate#findTeamIdsBeyondContentCap}
 * （ダッシュボードの件数バッジ・チャンネル一覧の母集団から親チーム上限を越えるチームを除く）の単体テスト。
 *
 * <p>単体版 {@link ScopeContentAccessGate#isBeyondTeamContentCap} と同じ規則（非公開チームで正式メンバー以上でない）を
 * 一括で判定し、公開側のチームは除かないこと、問い合わせが件数に比例しないことを固定する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261124-0159 PR-D4 共通の門の一括版（親チーム上限を越えるチーム）")
class ScopeContentAccessGateBeyondCapBatchTest {

    private static final Long USER = 10L;

    @Mock private AccessControlService accessControlService;
    @Mock private MembersOnlyTeamQuery membersOnlyTeamQuery;
    @InjectMocks private ScopeContentAccessGate gate;

    private static AccessControlService.TeamUserKey key(Long teamId) {
        return new AccessControlService.TeamUserKey(teamId, USER);
    }

    @Test
    @DisplayName("非公開チームで正式メンバー以上でないチーム（在籍サポーター・非在籍）だけを返し、公開側のチームは返さない")
    void 非公開チームの上限を越えるものだけ() {
        // 1: 公開側 / 2: 非公開・正式メンバー / 3: 非公開・在籍サポーター / 4: 非公開・非在籍
        when(membersOnlyTeamQuery.findMembersOnlyTeamIds(anyCollection())).thenReturn(Set.of(2L, 3L, 4L));
        when(accessControlService.getTeamMembershipStates(anyCollection())).thenReturn(Map.of(
                key(2L), new AccessControlService.TeamMembershipState(true, true),
                key(3L), new AccessControlService.TeamMembershipState(true, false),
                key(4L), new AccessControlService.TeamMembershipState(false, false)));

        assertThat(gate.findTeamIdsBeyondContentCap(USER, List.of(1L, 2L, 3L, 4L)))
                .containsExactlyInAnyOrder(3L, 4L);
    }

    @Test
    @DisplayName("非公開チームが無ければ在籍資格の問い合わせを撃たない（公開側だけなら問い合わせ 1 本）")
    void 公開側だけなら在籍を引かない() {
        when(membersOnlyTeamQuery.findMembersOnlyTeamIds(anyCollection())).thenReturn(Set.of());

        assertThat(gate.findTeamIdsBeyondContentCap(USER, List.of(1L, 2L))).isEmpty();
        verify(accessControlService, never()).getTeamMembershipStates(any());
    }

    @Test
    @DisplayName("空・null の入力は問い合わせを撃たず空、未ログインは非公開チームをすべて上限越えとする")
    void 境界() {
        assertThat(gate.findTeamIdsBeyondContentCap(USER, List.of())).isEmpty();
        assertThat(gate.findTeamIdsBeyondContentCap(USER, null)).isEmpty();
        verify(membersOnlyTeamQuery, never()).findMembersOnlyTeamIds(anyCollection());

        when(membersOnlyTeamQuery.findMembersOnlyTeamIds(anyCollection())).thenReturn(Set.of(5L));
        assertThat(gate.findTeamIdsBeyondContentCap(null, List.of(5L, 6L))).containsExactly(5L);
        verify(accessControlService, never()).getTeamMembershipStates(any());
    }
}
