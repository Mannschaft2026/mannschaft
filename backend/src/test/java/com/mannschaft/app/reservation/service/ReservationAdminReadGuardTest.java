package com.mannschaft.app.reservation.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.security.AccessGuard;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.core.Authentication;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link ReservationAdminReadGuard} の単体テスト（CMP-261124-0159 PR-W2・AC-0159-94）。
 * 管理者向け読み取りに親チーム上限を AND する。SYSTEM_ADMIN の既存の許可は変えない。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ReservationAdminReadGuard 単体テスト（管理者向け読み取り + 親チーム上限）")
class ReservationAdminReadGuardTest {

    private static final Long TEAM_ID = 10L;
    private static final Long USER_ID = 100L;

    @Mock
    private AccessGuard accessGuard;

    @Mock
    private AccessControlService accessControlService;

    @Mock
    private ScopeContentAccessGate scopeContentAccessGate;

    @InjectMocks
    private ReservationAdminReadGuard guard;

    private Authentication auth() {
        Authentication a = mock(Authentication.class);
        given(a.getName()).willReturn(String.valueOf(USER_ID));
        return a;
    }

    @Test
    @DisplayName("従来の管理者判定が偽なら拒否（上限は引かない）")
    void 非管理者は拒否() {
        Authentication a = mock(Authentication.class);
        given(accessGuard.isScopeAdmin(a, TEAM_ID, "TEAM")).willReturn(false);

        assertThat(guard.canReadAsAdmin(a, TEAM_ID)).isFalse();
        verify(scopeContentAccessGate, never()).isBeyondTeamContentCap(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    @DisplayName("管理者でも非公開チームで在籍を失い上限を越えるなら拒否（ロール残存の管理者）")
    void ロール残存の管理者は上限で拒否() {
        Authentication a = auth();
        given(accessGuard.isScopeAdmin(a, TEAM_ID, "TEAM")).willReturn(true);
        given(accessControlService.isSystemAdmin(USER_ID)).willReturn(false);
        given(scopeContentAccessGate.isBeyondTeamContentCap(USER_ID, TEAM_ID, "TEAM")).willReturn(true);

        assertThat(guard.canReadAsAdmin(a, TEAM_ID)).isFalse();
    }

    @Test
    @DisplayName("上限の内側の管理者（在籍 ADMIN・公開チーム）は従来どおり許可")
    void 上限の内側の管理者は許可() {
        Authentication a = auth();
        given(accessGuard.isScopeAdmin(a, TEAM_ID, "TEAM")).willReturn(true);
        given(accessControlService.isSystemAdmin(USER_ID)).willReturn(false);
        given(scopeContentAccessGate.isBeyondTeamContentCap(USER_ID, TEAM_ID, "TEAM")).willReturn(false);

        assertThat(guard.canReadAsAdmin(a, TEAM_ID)).isTrue();
    }

    @Test
    @DisplayName("SYSTEM_ADMIN の既存の許可は維持（上限を引かない）")
    void SYSTEM_ADMINは従来どおり許可() {
        Authentication a = auth();
        given(accessGuard.isScopeAdmin(a, TEAM_ID, "TEAM")).willReturn(true);
        given(accessControlService.isSystemAdmin(USER_ID)).willReturn(true);

        assertThat(guard.canReadAsAdmin(a, TEAM_ID)).isTrue();
        verify(scopeContentAccessGate, never()).isBeyondTeamContentCap(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString());
    }
}
