package com.mannschaft.app.queue;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.queue.service.QueueAccessGuard;
import com.mannschaft.app.queue.service.QueueContentAccessGate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * CMP-261124-0159 PR-W2: queue の中身を返す読み取りの入口（親チーム上限つきの共通の門）の単体テスト。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("QueueContentAccessGate 単体テスト（CMP-261124-0159）")
class QueueContentAccessGateTest {

    private static final Long USER_ID = 5L;
    private static final Long TEAM_ID = 10L;

    @Mock
    private ScopeContentAccessGate scopeContentAccessGate;

    @Mock
    private QueueAccessGuard accessGuard;

    @InjectMocks
    private QueueContentAccessGate gate;

    @Test
    @DisplayName("requireReadable: 共通の門へ TEAM スコープで委譲し、拒否はそのまま 403 COMMON_002 を伝える")
    void requireReadable_委譲と拒否の伝播() {
        willThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .given(scopeContentAccessGate).checkScopeContentAccess(USER_ID, TEAM_ID, "TEAM");

        assertThatThrownBy(() -> gate.requireReadable(USER_ID, TEAM_ID))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", CommonErrorCode.COMMON_002);
    }

    @Test
    @DisplayName("requireReadable: 許可なら例外なし")
    void requireReadable_許可() {
        assertThatCode(() -> gate.requireReadable(USER_ID, TEAM_ID)).doesNotThrowAnyException();
        verify(scopeContentAccessGate).checkScopeContentAccess(USER_ID, TEAM_ID, "TEAM");
    }

    @Test
    @DisplayName("requireAdminReadable: ADMIN で親チーム上限を越えなければ通る")
    void requireAdminReadable_許可() {
        given(scopeContentAccessGate.isBeyondTeamContentCapUnlessSystemAdmin(USER_ID, TEAM_ID, "TEAM")).willReturn(false);

        assertThatCode(() -> gate.requireAdminReadable(USER_ID, TEAM_ID)).doesNotThrowAnyException();
        verify(accessGuard).requireScopeAdmin(QueueScopeType.TEAM, TEAM_ID, USER_ID);
    }

    @Test
    @DisplayName("requireAdminReadable: 在籍を失ってロールだけ残った ADMIN（上限を越える）は 403 COMMON_002")
    void requireAdminReadable_ロール残存は上限で拒否() {
        given(scopeContentAccessGate.isBeyondTeamContentCapUnlessSystemAdmin(USER_ID, TEAM_ID, "TEAM")).willReturn(true);

        assertThatThrownBy(() -> gate.requireAdminReadable(USER_ID, TEAM_ID))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", CommonErrorCode.COMMON_002);
    }

    @Test
    @DisplayName("requireAdminReadable: ADMIN でなければ従来どおりの拒否で、上限の照会へ進まない")
    void requireAdminReadable_非ADMINは従来の拒否() {
        willThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .given(accessGuard).requireScopeAdmin(any(), any(), any());

        assertThatThrownBy(() -> gate.requireAdminReadable(USER_ID, TEAM_ID))
                .isInstanceOf(BusinessException.class);
        verify(scopeContentAccessGate, never()).isBeyondTeamContentCapUnlessSystemAdmin(any(), any(), any());
    }
}
