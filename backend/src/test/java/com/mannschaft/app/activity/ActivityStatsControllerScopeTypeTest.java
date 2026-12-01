package com.mannschaft.app.activity;

import com.mannschaft.app.activity.controller.ActivityStatsController;
import com.mannschaft.app.activity.dto.UpdateActivityStatsSettingsRequest;
import com.mannschaft.app.activity.service.ActivityScopeAccessGuard;
import com.mannschaft.app.activity.service.ActivityStatsService;
import com.mannschaft.app.activity.service.ActivityStatsSettingsService;
import com.mannschaft.app.activity.service.AutomaticActivityListService;
import com.mannschaft.app.common.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 活動統計コントローラーの scope_type 入力契約（検分指摘・CMP-261124-0159）。
 *
 * <p>列挙外の {@code scope_type} は {@code ActivityScopeType.valueOf} の {@link IllegalArgumentException}（共通ハンドラーで 500）
 * にせず、入力ミスとして 400 {@code COMMON_001} にする。判定は認可・サービス委譲より前に行う。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ActivityStatsController scope_type の入力契約")
class ActivityStatsControllerScopeTypeTest {

    @Mock private ActivityStatsService statsService;
    @Mock private ActivityScopeAccessGuard scopeAccessGuard;
    @Mock private AutomaticActivityListService automaticAccess;
    @Mock private ActivityStatsSettingsService settingsService;

    private static final Long SCOPE_ID = 7L;

    @ParameterizedTest
    @ValueSource(strings = {"CLUB", "team", "", " "})
    @DisplayName("設定 GET/PUT・統計・フィールド集計・エクスポートは列挙外の scope_type を 400 COMMON_001 にし、認可・サービスへ進まない")
    void 不正なスコープ種別_400(String raw) {
        ActivityStatsController controller =
                new ActivityStatsController(statsService, scopeAccessGuard, automaticAccess, settingsService);

        assertCommon001(() -> controller.getStatsSettings(raw, SCOPE_ID));
        assertCommon001(() -> controller.updateStatsSettings(raw, SCOPE_ID,
                new UpdateActivityStatsSettingsRequest(true, null)));
        assertCommon001(() -> controller.getStats(raw, SCOPE_ID, null, null, null, null));
        assertCommon001(() -> controller.getFieldStats(raw, SCOPE_ID, 1L, "score", "MONTH"));
        assertCommon001(() -> controller.exportCsv(raw, SCOPE_ID, null, null, null, null));
        Mockito.verifyNoInteractions(scopeAccessGuard, settingsService, statsService, automaticAccess);
    }

    private static void assertCommon001(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call)
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode()).isEqualTo("COMMON_001"));
    }
}
