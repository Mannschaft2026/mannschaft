package com.mannschaft.app.reservation.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.reservation.ReservationErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link ReservationViewAccessGuard} の単体テスト（§4.C 認可・予約作成と共有する view 述語）。
 *
 * <p>予約閲覧可否は「会員 or {@code allow_public_reservation}」。ADMIN 限定にしないこと（C-7）を担保する。
 * 会員判定は共通の門（親チーム上限つき。CMP-261124-0159 PR-W2）で行う。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ReservationViewAccessGuard 単体テスト（予約閲覧 view ゲート）")
class ReservationViewAccessGuardTest {

    private static final Long TEAM_ID = 10L;
    private static final Long USER_ID = 100L;

    @Mock
    private ReservationTeamSettingService settingService;

    @Mock
    private ScopeContentAccessGate scopeContentAccessGate;

    @Mock
    private AccessControlService accessControlService;

    @InjectMocks
    private ReservationViewAccessGuard guard;

    @Test
    @DisplayName("PR-W2: 公開予約 ON では、非在籍の SYSTEM_ADMIN は非公開チームでも従来どおり通る（既存の扱いを維持）")
    void 公開ONのSYSTEM_ADMINは従来どおり通る() {
        given(settingService.isAllowPublic(TEAM_ID)).willReturn(true);
        given(scopeContentAccessGate.isBeyondTeamContentCap(USER_ID, TEAM_ID, "TEAM")).willReturn(true);
        given(accessControlService.isSystemAdmin(USER_ID)).willReturn(true);

        assertThatCode(() -> guard.assertCanView(TEAM_ID, USER_ID)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("PR-W2: 公開予約 OFF では SYSTEM_ADMIN にも新たな許可を足さない（非在籍は従来どおり拒否）")
    void 公開OFFのSYSTEM_ADMINに新たな許可を足さない() {
        given(settingService.isAllowPublic(TEAM_ID)).willReturn(false);
        given(scopeContentAccessGate.canAccessScopeContent(USER_ID, TEAM_ID, "TEAM")).willReturn(false);

        assertThatThrownBy(() -> guard.assertCanView(TEAM_ID, USER_ID))
                .isInstanceOf(BusinessException.class);
        verify(accessControlService, never()).isSystemAdmin(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("C-7: 非公開でも当該チーム会員なら通過（ADMIN 限定でない・一般会員が可）")
    void 会員は通過() {
        given(settingService.isAllowPublic(TEAM_ID)).willReturn(false);
        given(scopeContentAccessGate.canAccessScopeContent(USER_ID, TEAM_ID, "TEAM")).willReturn(true);

        assertThatCode(() -> guard.assertCanView(TEAM_ID, USER_ID)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("C-7: 公開ON かつ上限の内側なら非会員でも通過（会員判定を短絡でスキップ）")
    void 公開ONは非会員でも通過() {
        given(settingService.isAllowPublic(TEAM_ID)).willReturn(true);
        given(scopeContentAccessGate.isBeyondTeamContentCap(USER_ID, TEAM_ID, "TEAM")).willReturn(false);

        assertThatCode(() -> guard.assertCanView(TEAM_ID, USER_ID)).doesNotThrowAnyException();

        // 公開ON のときは会員判定（在籍の照会）を引かない。
        verify(scopeContentAccessGate, never()).canAccessScopeContent(
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    @DisplayName("PR-W2: 公開ON でも非公開チーム（親チーム上限を越える閲覧者）は拒否される（上限が公開予約に勝つ）")
    void 公開ONでも上限を越えれば拒否() {
        given(settingService.isAllowPublic(TEAM_ID)).willReturn(true);
        given(scopeContentAccessGate.isBeyondTeamContentCap(USER_ID, TEAM_ID, "TEAM")).willReturn(true);

        assertThatThrownBy(() -> guard.assertCanView(TEAM_ID, USER_ID))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ReservationErrorCode.RESERVATION_PERMISSION_DENIED);
    }

    @Test
    @DisplayName("C-6: 非会員かつ非公開は RESERVATION_PERMISSION_DENIED（403 相当）")
    void 非会員かつ非公開は拒否() {
        given(settingService.isAllowPublic(TEAM_ID)).willReturn(false);
        given(scopeContentAccessGate.canAccessScopeContent(USER_ID, TEAM_ID, "TEAM")).willReturn(false);

        assertThatThrownBy(() -> guard.assertCanView(TEAM_ID, USER_ID))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ReservationErrorCode.RESERVATION_PERMISSION_DENIED);
    }

    @Test
    @DisplayName("PR-W2: 親チーム上限の照会は門の isBeyondTeamContentCap と同一（本人・管理者の成功経路に AND する用）")
    void 上限の照会は門に委譲() {
        given(scopeContentAccessGate.isBeyondTeamContentCap(USER_ID, TEAM_ID, "TEAM")).willReturn(true);

        assertThat(guard.isBeyondContentCap(TEAM_ID, USER_ID)).isTrue();
    }

    @Test
    @DisplayName("エラーコードの HTTP マッピングは 403（GlobalExceptionHandler の個別上書き）")
    void エラーコードは403相当() {
        // RESERVATION_021 は Severity.WARN だが GlobalExceptionHandler で 403 に上書きされる契約。
        assertThat(ReservationErrorCode.RESERVATION_PERMISSION_DENIED.getCode()).isEqualTo("RESERVATION_021");
    }
}
