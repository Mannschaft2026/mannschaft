package com.mannschaft.app.ticket;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.ticket.service.TicketAccessGuard;
import com.mannschaft.app.ticket.service.TicketContentAccessGate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * CMP-261124-0159 PR-W2: ticket の中身を返す読み取りの入口（親チーム上限つきの共通の門）の単体テスト。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("TicketContentAccessGate 単体テスト（CMP-261124-0159）")
class TicketContentAccessGateTest {

    private static final Long USER_ID = 5L;
    private static final Long TEAM_ID = 10L;

    @Mock
    private ScopeContentAccessGate scopeContentAccessGate;

    @Mock
    private TicketAccessGuard ticketAccessGuard;

    @InjectMocks
    private TicketContentAccessGate gate;

    @Test
    @DisplayName("requireReadable: 共通の門へ TEAM スコープで委譲し、拒否は 403 COMMON_002 のまま伝わる")
    void requireReadable_拒否の伝播() {
        willThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .given(scopeContentAccessGate).checkScopeContentAccess(USER_ID, TEAM_ID, "TEAM");

        assertThatThrownBy(() -> gate.requireReadable(TEAM_ID, USER_ID))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", CommonErrorCode.COMMON_002);
    }

    @Test
    @DisplayName("requireAdminReadable: ADMIN で親チーム上限を越えなければ通る")
    void requireAdminReadable_許可() {
        given(scopeContentAccessGate.isBeyondTeamContentCap(USER_ID, TEAM_ID, "TEAM")).willReturn(false);

        assertThatCode(() -> gate.requireAdminReadable(TEAM_ID, USER_ID)).doesNotThrowAnyException();
        verify(ticketAccessGuard).requireTeamAdmin(TEAM_ID, USER_ID);
    }

    @Test
    @DisplayName("requireAdminReadable: 在籍を失ってロールだけ残った ADMIN（上限を越える）は 403 COMMON_002")
    void requireAdminReadable_ロール残存は上限で拒否() {
        given(scopeContentAccessGate.isBeyondTeamContentCap(USER_ID, TEAM_ID, "TEAM")).willReturn(true);

        assertThatThrownBy(() -> gate.requireAdminReadable(TEAM_ID, USER_ID))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", CommonErrorCode.COMMON_002);
    }

    @Test
    @DisplayName("requireAdminReadable: ADMIN でなければ従来の拒否で、上限の照会へ進まない")
    void requireAdminReadable_非ADMINは従来の拒否() {
        willThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .given(ticketAccessGuard).requireTeamAdmin(any(), any());

        assertThatThrownBy(() -> gate.requireAdminReadable(TEAM_ID, USER_ID)).isInstanceOf(BusinessException.class);
        verify(scopeContentAccessGate, never()).isBeyondTeamContentCap(any(), any(), any());
    }

    @Test
    @DisplayName("requireOwnDataReadable: 上限を越える閲覧者は「チケットが存在しない」と同一の 404（TICKET_002）")
    void requireOwnDataReadable_上限越えは不在と同一応答() {
        given(scopeContentAccessGate.isBeyondTeamContentCap(USER_ID, TEAM_ID, "TEAM")).willReturn(true);

        assertThatThrownBy(() -> gate.requireOwnDataReadable(TEAM_ID, USER_ID))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", TicketErrorCode.BOOK_NOT_FOUND);
    }

    @Test
    @DisplayName("requireOwnDataReadable / isBeyondContentCap: 上限を越えなければ従来どおり（公開チームの挙動不変）")
    void 自己スコープ_上限を越えなければ従来どおり() {
        given(scopeContentAccessGate.isBeyondTeamContentCap(USER_ID, TEAM_ID, "TEAM")).willReturn(false);

        assertThatCode(() -> gate.requireOwnDataReadable(TEAM_ID, USER_ID)).doesNotThrowAnyException();
        assertThat(gate.isBeyondContentCap(TEAM_ID, USER_ID)).isFalse();
    }
}
