package com.mannschaft.app.activity;

import com.mannschaft.app.activity.controller.ActivityStatsController;
import com.mannschaft.app.activity.service.ActivityScopeAccessGuard;
import com.mannschaft.app.activity.service.ActivityStatsService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.SecurityUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.Mock;

/**
 * 活動統計コントローラーの認可ゲート契約テスト（AC-8）。
 *
 * <p>統計・エクスポートは Controller 層で {@link ActivityScopeAccessGuard#checkScopeContentAccess} を先行実行し、
 * 非会員には 403（COMMON_002）を返す。サービスへは委譲されないことを検証する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ActivityStatsController 認可ゲート契約テスト")
class ActivityStatsControllerAuthzTest {

    @Mock private ActivityStatsService statsService;
    @Mock private ActivityScopeAccessGuard scopeAccessGuard;
    @Mock private com.mannschaft.app.activity.service.AutomaticActivityListService automaticAccess;
    @Mock private com.mannschaft.app.activity.service.ActivityStatsSettingsService settingsService;

    private ActivityStatsController controller;
    private MockedStatic<SecurityUtils> securityUtils;

    private static final Long USER_ID = 100L;
    private static final Long SCOPE_ID = 7L;

    @BeforeEach
    void setUp() {
        controller = new ActivityStatsController(statsService, scopeAccessGuard, automaticAccess, settingsService);
        securityUtils = Mockito.mockStatic(SecurityUtils.class);
        securityUtils.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
    }

    @AfterEach
    void tearDown() {
        securityUtils.close();
    }

    // AC-8 / AC-0159-71: 統計取得は MEMBER 以上でなければ403、サービス非委譲
    @Test
    @DisplayName("getStats_閲覧資格なしは403（COMMON_002）でサービス非委譲")
    void 統計_他スコープ_403() {
        willThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .given(scopeAccessGuard).checkRegularMemberOrAbove(USER_ID, ActivityScopeType.TEAM, SCOPE_ID);

        assertThatThrownBy(() -> controller.getStats("TEAM", SCOPE_ID, null, null, null, null))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                        .isEqualTo("COMMON_002"));
        verify(statsService, never()).getStats(any(), any(), any(), any(), any(), any(),
                org.mockito.ArgumentMatchers.anyBoolean());
    }

    // AC-8 / F06.4 §15.4: フィールド集計は MEMBER 以上でなければ403、サービス非委譲
    @Test
    @DisplayName("getFieldStats_MEMBER未満（サポーター・部外者）は403（COMMON_002）でサービス非委譲")
    void フィールド集計_他スコープ_403() {
        willThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .given(scopeAccessGuard).checkRegularMemberOrAbove(USER_ID, ActivityScopeType.TEAM, SCOPE_ID);

        assertThatThrownBy(() -> controller.getFieldStats("TEAM", SCOPE_ID, 1L, "key", "MONTH"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                        .isEqualTo("COMMON_002"));
        verify(statsService, never()).getFieldStats(any(), any(), any(), any(), any());
    }

    // AC-8: CSVエクスポートも403、サービス非委譲
    @Test
    @DisplayName("exportCsv_他スコープ会員は403（COMMON_002）でサービス非委譲")
    void エクスポート_他スコープ_403() {
        willThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .given(scopeAccessGuard).checkScopeContentAccess(USER_ID, ActivityScopeType.TEAM, SCOPE_ID);

        assertThatThrownBy(() -> controller.exportCsv("TEAM", SCOPE_ID, null, null, null, null))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                        .isEqualTo("COMMON_002"));
        verify(statsService, never()).exportCsvWithAutomaticAccess(any(), any(), any(), any(), any(), any(), any(),
                any(), any(), org.mockito.ArgumentMatchers.anyBoolean());
    }

    // AC-0159-77: MEMBER は設定 OFF なら上位参加者を見せない、管理者は常に見せる
    @Test
    @DisplayName("getStats_MEMBERは設定OFFで上位参加者なし・管理者は常にあり（サービスへの可視フラグ）")
    void 統計_上位参加者の可視フラグ() {
        given(scopeAccessGuard.isAdminOrAbove(USER_ID, ActivityScopeType.TEAM, SCOPE_ID)).willReturn(false);
        given(settingsService.topParticipantsVisibleToMembers(ActivityScopeType.TEAM, SCOPE_ID)).willReturn(false);

        controller.getStats("TEAM", SCOPE_ID, null, null, null, null);

        verify(scopeAccessGuard).checkRegularMemberOrAbove(USER_ID, ActivityScopeType.TEAM, SCOPE_ID);
        verify(statsService).getStats(ActivityScopeType.TEAM, SCOPE_ID, null, null, null, null, false);
    }

    @Test
    @DisplayName("getStats_管理者は設定を引かずに上位参加者あり")
    void 統計_管理者は常に可視() {
        given(scopeAccessGuard.isAdminOrAbove(USER_ID, ActivityScopeType.TEAM, SCOPE_ID)).willReturn(true);

        controller.getStats("TEAM", SCOPE_ID, null, null, null, "WEEK");

        verify(statsService).getStats(ActivityScopeType.TEAM, SCOPE_ID, null, null, null, "WEEK", true);
        verify(settingsService, never()).topParticipantsVisibleToMembers(any(), any());
    }
}
