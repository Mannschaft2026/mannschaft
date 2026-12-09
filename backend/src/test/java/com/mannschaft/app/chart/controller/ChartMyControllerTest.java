package com.mannschaft.app.chart.controller;

import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.chart.dto.MyChartDetailResponse;
import com.mannschaft.app.chart.service.ChartMyFacade;
import com.mannschaft.app.chart.service.ChartRecordService;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.security.SelfScopedEndpoint;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;

/**
 * {@link ChartMyController} の単体テスト。
 *
 * <p>ChartMyController#listMyCharts の自己スコープ性を固定する契約テスト。
 * {@code ChartRecordService#listMyCharts} は customerUserId=
 * {@code SecurityUtils.getCurrentUserId()} で絞り込むのみで、teamId は任意の絞り込み条件に
 * すぎず他人のカルテを主体として取得する経路が構造的に無い。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ChartMyController 単体テスト")
class ChartMyControllerTest {

    @Mock
    private ChartRecordService chartRecordService;

    @Mock
    private ChartMyFacade chartMyFacade;

    @InjectMocks
    private ChartMyController controller;

    private static final Long USER_ID = 100L;
    private static final Long TEAM_ID = 300L;

    private MockedStatic<SecurityUtils> securityUtils;

    @BeforeEach
    void setUpSecurityUtils() {
        securityUtils = Mockito.mockStatic(SecurityUtils.class);
        securityUtils.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
    }

    @AfterEach
    void tearDownSecurityUtils() {
        securityUtils.close();
    }

    @Test
    @DisplayName("listMyCharts は SecurityUtils.getCurrentUserId() を customerUserId として渡す")
    void listMyCharts_boundToCurrentUserOnly() {
        org.mockito.BDDMockito.given(chartRecordService.listMyCharts(any(), any(), any()))
            .willReturn(Page.empty());

        controller.listMyCharts(TEAM_ID, 0, 20);

        verify(chartRecordService).listMyCharts(USER_ID, TEAM_ID, PageRequest.of(0, 20));
    }

    @Test
    @DisplayName("ChartMyController#getMyChart は SecurityUtils.getCurrentUserId() を本人として渡し、id は絞り込み条件にすぎない（AC-9）")
    void getMyChart_boundToCurrentUserOnly() {
        MyChartDetailResponse detail = new MyChartDetailResponse(
                55L, TEAM_ID, null, USER_ID, null, null, null, null, null, null, null, java.util.List.of());
        org.mockito.BDDMockito.given(chartMyFacade.getMyChart(USER_ID, 55L)).willReturn(detail);

        var response = controller.getMyChart(55L);

        verify(chartMyFacade).getMyChart(USER_ID, 55L);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getData()).isSameAs(detail);
    }

    @Test
    @DisplayName("/me/{id} は /me と同じクラス単位の RequireFeature（FEATURE_EXTENDED_SCOPE_ENABLED）に従い、自己スコープの印を持つ")
    void getMyChart_sharesFeatureGateWithList() throws Exception {
        RequireFeature feature = ChartMyController.class.getAnnotation(RequireFeature.class);
        assertThat(feature).isNotNull();
        assertThat(feature.value()).containsExactly("FEATURE_EXTENDED_SCOPE_ENABLED");
        var method = ChartMyController.class.getMethod("getMyChart", Long.class);
        assertThat(method.getAnnotation(RequireFeature.class))
                .as("メソッド側で別のフラグに上書きしない（/me と揃える）").isNull();
        assertThat(method.getAnnotation(SelfScopedEndpoint.class)).isNotNull();
    }
}
