package com.mannschaft.app.team.service;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.team.dto.TeamResponse;
import com.mannschaft.app.team.dto.TeamSummaryResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;

@DisplayName("TeamClosurePolicy 単体テスト（陣 A3-4 追補）")
class TeamClosurePolicyTest {

    private final ExtendedScopeGate gate = Mockito.mock(ExtendedScopeGate.class);
    private final TeamClosurePolicy policy = new TeamClosurePolicy(gate);

    private static ApiResponse<TeamResponse> detail() {
        return ApiResponse.of(TeamResponse.builder().slug("t").social(new TeamResponse.TeamSocialDto(2L, 5L)).build());
    }

    @Test
    @DisplayName("閉鎖中: 詳細のサポーター数は 0、フレンド数は保つ（キャッシュ済みの値でも 0）")
    void 閉鎖中は詳細のサポーター数が0() {
        given(gate.isClosed()).willReturn(true);
        TeamResponse r = policy.applySupporterCount(detail()).getData();
        assertThat(r.getSocial().supporterCount()).isZero();
        assertThat(r.getSocial().teamFriendCount()).isEqualTo(2L);
    }

    @Test
    @DisplayName("開放中: 詳細はそのまま")
    void 開放中は詳細そのまま() {
        given(gate.isClosed()).willReturn(false);
        assertThat(policy.applySupporterCount(detail()).getData().getSocial().supporterCount()).isEqualTo(5L);
    }

    @Test
    @DisplayName("閉鎖中: 一覧のサポーター数は 0。開放中はそのまま")
    void 一覧のサポーター数() {
        PagedResponse<TeamSummaryResponse> page = PagedResponse.of(
                List.of(new TeamSummaryResponse("t", "t", "n", "x", "PUBLIC", 3, 1L, 7L)),
                new PagedResponse.PageMeta(1, 0, 20, 1));
        given(gate.isClosed()).willReturn(true);
        assertThat(policy.applySupporterCount(page).getData().get(0).getSupporterCount()).isZero();
        given(gate.isClosed()).willReturn(false);
        assertThat(policy.applySupporterCount(page).getData().get(0).getSupporterCount()).isEqualTo(7L);
    }
}
