package com.mannschaft.app.actionmemo.service;

import com.mannschaft.app.actionmemo.dto.AvailableTeamResponse;
import com.mannschaft.app.common.ScopeContentAccessGate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link ActionMemoPostTargetService} 単体テスト（CMP-261124-0159 PR-E2EFIX）。
 * 投稿先の候補から、共通の門の区分 (b) で上限を越える（非公開チームで正式メンバー以上でない）チームだけを除く。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ActionMemoPostTargetService: 投稿先の候補は投稿の判定と同じ基準で絞る")
class ActionMemoPostTargetServiceTest {

    private static final Long USER_ID = 7L;

    @Mock
    private ActionMemoScopeService actionMemoScopeService;

    @Mock
    private ScopeContentAccessGate scopeContentAccessGate;

    @InjectMocks
    private ActionMemoPostTargetService service;

    private static AvailableTeamResponse team(Long id, boolean isDefault) {
        return AvailableTeamResponse.builder().id(id).name("team-" + id).isDefault(isDefault).build();
    }

    @Test
    @DisplayName("上限を越えるチーム（区分 (b)）だけを除き、残りは入力順と is_default を保つ")
    void 上限を越えるチームだけを除く() {
        given(actionMemoScopeService.getAvailableTeams(USER_ID))
                .willReturn(List.of(team(10L, false), team(20L, true), team(30L, false)));
        given(scopeContentAccessGate.findTeamIdsBeyondContentCapWithoutExemption(USER_ID, List.of(10L, 20L, 30L)))
                .willReturn(Set.of(20L));

        List<AvailableTeamResponse> result = service.getAvailableTeams(USER_ID);

        assertThat(result).extracting(AvailableTeamResponse::getId).containsExactly(10L, 30L);
    }

    @Test
    @DisplayName("上限を越えるチームが無ければ候補はそのまま（公開チームの挙動は変えない）")
    void 上限を越えるチームが無ければそのまま() {
        List<AvailableTeamResponse> teams = List.of(team(10L, true), team(20L, false));
        given(actionMemoScopeService.getAvailableTeams(USER_ID)).willReturn(teams);
        given(scopeContentAccessGate.findTeamIdsBeyondContentCapWithoutExemption(USER_ID, List.of(10L, 20L)))
                .willReturn(Set.of());

        assertThat(service.getAvailableTeams(USER_ID)).isEqualTo(teams);
    }

    @Test
    @DisplayName("所属チームが無ければ門を照会しない")
    void 所属チームが無ければ門を照会しない() {
        given(actionMemoScopeService.getAvailableTeams(USER_ID)).willReturn(List.of());

        assertThat(service.getAvailableTeams(USER_ID)).isEmpty();
        verify(scopeContentAccessGate, never()).findTeamIdsBeyondContentCapWithoutExemption(any(), any());
    }
}
