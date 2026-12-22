package com.mannschaft.app.tournament.leaguetransfer;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.tournament.TournamentErrorCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link TeamLeagueTransferController} の親チーム上限の単体テスト（CMP-261124-0159 PR-W9・AC-0159-25）。
 *
 * <p>{@link LeagueTransferService} はコンストラクタ署名が凍結ストアの照合キーのため触れず、上限は Controller が課す。
 * 拒否は従来の閲覧拒否（{@code LEAGUE_TRANSFER_VIEW_FORBIDDEN}）と同一で、上限越えのときサービスへ進まない。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("TeamLeagueTransferController 親チーム上限（CMP-261124-0159 PR-W9）")
class TeamLeagueTransferControllerTest {

    private static final Long USER_ID = 5L;
    private static final Long TEAM_ID = 77L;

    @Mock private LeagueTransferService transferService;
    @Mock private ScopeContentAccessGate scopeContentAccessGate;

    @InjectMocks
    private TeamLeagueTransferController controller;

    @BeforeEach
    void authenticate() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(String.valueOf(USER_ID), "N/A", List.of()));
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("親チーム上限越え（非公開チームの在籍サポーター・ロールだけ残った管理者）は従来の閲覧拒否で、サービスへ進まない")
    void beyondCap_forbiddenWithoutCallingService() {
        given(scopeContentAccessGate.isSystemAdmin(USER_ID)).willReturn(false);
        given(scopeContentAccessGate.isBeyondTeamContentCap(USER_ID, TEAM_ID, "TEAM")).willReturn(true);

        assertThatThrownBy(() -> controller.listTeamTransfers(TEAM_ID))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(TournamentErrorCode.LEAGUE_TRANSFER_VIEW_FORBIDDEN);
        verify(transferService, never()).listTeamTransfers(TEAM_ID, USER_ID);
    }

    @Test
    @DisplayName("上限内は従来どおりサービスの認可（MEMBER 以上）へ進む")
    void withinCap_delegatesToService() {
        given(scopeContentAccessGate.isSystemAdmin(USER_ID)).willReturn(false);
        given(scopeContentAccessGate.isBeyondTeamContentCap(USER_ID, TEAM_ID, "TEAM")).willReturn(false);
        given(transferService.listTeamTransfers(TEAM_ID, USER_ID)).willReturn(List.of());

        assertThat(controller.listTeamTransfers(TEAM_ID).getBody()).isNotNull();
        verify(transferService).listTeamTransfers(TEAM_ID, USER_ID);
    }

    @Test
    @DisplayName("SYSTEM_ADMIN は従来どおり上限を引かずにサービスへ進む（結果を変えない）")
    void systemAdmin_unchanged() {
        given(scopeContentAccessGate.isSystemAdmin(USER_ID)).willReturn(true);
        given(transferService.listTeamTransfers(TEAM_ID, USER_ID)).willReturn(List.of());

        controller.listTeamTransfers(TEAM_ID);

        verify(scopeContentAccessGate, never()).isBeyondTeamContentCap(USER_ID, TEAM_ID, "TEAM");
    }
}
