package com.mannschaft.app.chart.service;

import com.mannschaft.app.chart.ChartErrorCode;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link ChartAccessAuthorizer} の単体テスト（CMP-261205-2113 AC-1〜AC-8）。
 *
 * <p>カルテの管理経路は「共通の門で中身の読み取りを許され、かつ ADMIN または MANAGE_CHARTS を持つ DEPUTY_ADMIN」
 * だけに許す。判定は共通の門 {@link ScopeContentAccessGate} だけを使い、AccessControlService を直接呼ばない。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ChartAccessAuthorizer 単体テスト（カルテの管理経路の認可）")
class ChartAccessAuthorizerTest {

    private static final Long USER_ID = 100L;
    private static final Long TEAM_ID = 1L;

    @Mock private ScopeContentAccessGate scopeContentAccessGate;

    @InjectMocks private ChartAccessAuthorizer authorizer;

    @Test
    @DisplayName("中身の読み取りを門が拒めば 403 COMMON_002 で、管理権限の照会まで進まない")
    void 門が拒否_403_権限照会なし() {
        willThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .given(scopeContentAccessGate).checkScopeContentAccess(USER_ID, TEAM_ID, "TEAM");

        assertThatThrownBy(() -> authorizer.requireManage(USER_ID, TEAM_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(CommonErrorCode.COMMON_002));
        verify(scopeContentAccessGate, never()).hasScopeAdminOrPermission(anyLong(), anyLong(), anyString(), anyString());
    }

    @Test
    @DisplayName("在籍していても ADMIN でも MANAGE_CHARTS 付き DEPUTY_ADMIN でもなければ 403 COMMON_002")
    void 管理権限なし_403() {
        given(scopeContentAccessGate.hasScopeAdminOrPermission(USER_ID, TEAM_ID, "TEAM", "MANAGE_CHARTS"))
                .willReturn(false);

        assertThatThrownBy(() -> authorizer.requireManage(USER_ID, TEAM_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(CommonErrorCode.COMMON_002));
    }

    @Test
    @DisplayName("門を通り、ADMIN または MANAGE_CHARTS 付き DEPUTY_ADMIN なら通す（門→権限の順に判定する）")
    void 管理権限あり_通過() {
        given(scopeContentAccessGate.hasScopeAdminOrPermission(any(), any(), any(), any())).willReturn(true);

        assertThatCode(() -> authorizer.requireManage(USER_ID, TEAM_ID)).doesNotThrowAnyException();

        InOrder order = inOrder(scopeContentAccessGate);
        order.verify(scopeContentAccessGate).checkScopeContentAccess(USER_ID, TEAM_ID, "TEAM");
        order.verify(scopeContentAccessGate).hasScopeAdminOrPermission(USER_ID, TEAM_ID, "TEAM", "MANAGE_CHARTS");
    }

    // ─── CMP-261205-2114: カルテの顧客はチームに在籍する有効な正式メンバーに限る ───

    private static final Long CUSTOMER_ID = 200L;

    @Test
    @DisplayName("顧客がチームに在籍する有効な正式メンバーでなければ 422 CHART_015（CMP-261205-2114）")
    void 顧客が在籍していない_CHART015() {
        given(scopeContentAccessGate.isActiveRegularTeamMember(CUSTOMER_ID, TEAM_ID)).willReturn(false);

        assertThatThrownBy(() -> authorizer.requireCustomerInTeam(CUSTOMER_ID, TEAM_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ChartErrorCode.CUSTOMER_NOT_IN_TEAM));
        verify(scopeContentAccessGate).isActiveRegularTeamMember(CUSTOMER_ID, TEAM_ID);
    }

    @Test
    @DisplayName("顧客 ID が null（匿名化済み）なら 422 CHART_015（CMP-261205-2114）")
    void 顧客null_CHART015() {
        assertThatThrownBy(() -> authorizer.requireCustomerInTeam(null, TEAM_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ChartErrorCode.CUSTOMER_NOT_IN_TEAM));
    }

    @Test
    @DisplayName("顧客がチームに在籍する有効な正式メンバーなら通す（判定は門の委譲だけ）（CMP-261205-2114）")
    void 顧客が在籍している_通過() {
        given(scopeContentAccessGate.isActiveRegularTeamMember(CUSTOMER_ID, TEAM_ID)).willReturn(true);

        assertThatCode(() -> authorizer.requireCustomerInTeam(CUSTOMER_ID, TEAM_ID)).doesNotThrowAnyException();
        verify(scopeContentAccessGate).isActiveRegularTeamMember(CUSTOMER_ID, TEAM_ID);
    }

    // ─── CMP-261206-1753: カルテの担当者はチームの管理者として在籍する有効な利用者に限る ───

    private static final Long STAFF_ID = 300L;

    @Test
    @DisplayName("担当者がチームの管理者として在籍していなければ 422 CHART_022（CMP-261206-1753）")
    void 担当者が在籍していない_CHART022() {
        given(scopeContentAccessGate.isActiveTeamStaff(STAFF_ID, TEAM_ID)).willReturn(false);

        assertThatThrownBy(() -> authorizer.requireStaffInTeam(STAFF_ID, TEAM_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ChartErrorCode.STAFF_NOT_IN_TEAM));
        verify(scopeContentAccessGate).isActiveTeamStaff(STAFF_ID, TEAM_ID);
    }

    @Test
    @DisplayName("担当者がチームの管理者として在籍していれば通す（判定は門の委譲だけ）（CMP-261206-1753）")
    void 担当者が在籍している_通過() {
        given(scopeContentAccessGate.isActiveTeamStaff(STAFF_ID, TEAM_ID)).willReturn(true);

        assertThatCode(() -> authorizer.requireStaffInTeam(STAFF_ID, TEAM_ID)).doesNotThrowAnyException();
        verify(scopeContentAccessGate).isActiveTeamStaff(STAFF_ID, TEAM_ID);
    }

    @Test
    @DisplayName("担当者 ID が null（担当者なし）なら照会せずに通す（CMP-261206-1753）")
    void 担当者null_素通り() {
        assertThatCode(() -> authorizer.requireStaffInTeam(null, TEAM_ID)).doesNotThrowAnyException();
        verify(scopeContentAccessGate, never()).isActiveTeamStaff(any(), any());
    }

    @Test
    @DisplayName("担当者候補は門の listActiveTeamStaffIds（isActiveTeamStaff を共有）の結果をそのまま返す（CMP-261207-0105）")
    void 担当者候補_門へ委譲() {
        given(scopeContentAccessGate.listActiveTeamStaffIds(TEAM_ID)).willReturn(java.util.List.of(5L, 9L));
        assertThat(authorizer.listStaffCandidateIds(TEAM_ID)).containsExactly(5L, 9L);
        verify(scopeContentAccessGate).listActiveTeamStaffIds(TEAM_ID);
    }
}
