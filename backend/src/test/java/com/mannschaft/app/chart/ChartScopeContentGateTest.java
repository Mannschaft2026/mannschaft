package com.mannschaft.app.chart;

import com.mannschaft.app.chart.repository.ChartCustomFieldRepository;
import com.mannschaft.app.chart.repository.ChartFormulaRepository;
import com.mannschaft.app.chart.repository.ChartIntakeFormRepository;
import com.mannschaft.app.chart.repository.ChartRecordRepository;
import com.mannschaft.app.chart.repository.ChartRecordTemplateRepository;
import com.mannschaft.app.chart.repository.ChartSectionSettingRepository;
import com.mannschaft.app.chart.service.ChartFormulaService;
import com.mannschaft.app.chart.service.ChartIntakeFormService;
import com.mannschaft.app.chart.service.ChartSettingsService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * CMP-261124-0159 PR-W6: カルテの読み取りが共通の門（親チーム上限を含む）を通ること。
 * 門が拒否したら、対象の有無を確かめる検索（存在オラクル）にも、データの取得にも進まない。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261124-0159 PR-W6 chart の門")
class ChartScopeContentGateTest {

    private static final Long TEAM_ID = 10L;
    private static final Long CHART_ID = 20L;
    private static final Long USER_ID = 30L;

    @Mock private ScopeContentAccessGate scopeContentAccessGate;
    @Mock private AccessControlService accessControlService;
    @Mock private ChartRecordRepository recordRepository;
    @Mock private ChartFormulaRepository formulaRepository;
    @Mock private ChartIntakeFormRepository intakeFormRepository;
    @Mock private ChartCustomFieldRepository customFieldRepository;
    @Mock private ChartSectionSettingRepository sectionSettingRepository;
    @Mock private ChartRecordTemplateRepository recordTemplateRepository;

    @InjectMocks private com.mannschaft.app.chart.service.ChartRecordService recordService;
    @InjectMocks private ChartFormulaService formulaService;
    @InjectMocks private ChartIntakeFormService intakeFormService;
    @InjectMocks private ChartSettingsService settingsService;

    @BeforeEach
    void gateDenies() {
        org.mockito.Mockito.lenient().doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .when(scopeContentAccessGate).checkScopeContentAccess(USER_ID, TEAM_ID, "TEAM");
    }

    private static void assertDenied(Throwable t) {
        assertThat(t).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) t).getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002);
    }

    @Test
    @DisplayName("薬剤レシピ一覧: 門が拒否したらカルテの有無を確かめず、直呼びもしない")
    void formulas() {
        assertThatThrownBy(() -> formulaService.listFormulas(TEAM_ID, CHART_ID, USER_ID)).satisfies(
                ChartScopeContentGateTest::assertDenied);
        verifyNoInteractions(recordRepository, formulaRepository);
        verify(accessControlService, never()).checkMembership(any(), any(), any());
    }

    @Test
    @DisplayName("問診票一覧: 門が拒否したらカルテの有無を確かめない")
    void intakeForms() {
        assertThatThrownBy(() -> intakeFormService.getIntakeForms(TEAM_ID, CHART_ID, USER_ID)).satisfies(
                ChartScopeContentGateTest::assertDenied);
        verifyNoInteractions(recordRepository, intakeFormRepository);
    }

    @Test
    @DisplayName("経過・セクション設定・カスタム項目・カルテテンプレート: 門が拒否したら何も取得しない")
    void settingsReads() {
        assertThatThrownBy(() -> settingsService.getProgressData(TEAM_ID, 1L, USER_ID, null, null, null))
                .satisfies(ChartScopeContentGateTest::assertDenied);
        assertThatThrownBy(() -> settingsService.getSectionSettings(TEAM_ID, USER_ID))
                .satisfies(ChartScopeContentGateTest::assertDenied);
        assertThatThrownBy(() -> settingsService.listCustomFields(TEAM_ID, USER_ID))
                .satisfies(ChartScopeContentGateTest::assertDenied);
        assertThatThrownBy(() -> settingsService.listRecordTemplates(TEAM_ID, USER_ID))
                .satisfies(ChartScopeContentGateTest::assertDenied);
        verifyNoInteractions(recordRepository, customFieldRepository, sectionSettingRepository,
                recordTemplateRepository);
        verify(accessControlService, never()).checkMembership(any(), any(), any());
    }

    @Test
    @DisplayName("門を通った後の存在確認は従来どおり（不在は CHART_001）")
    void passedGateThenNotFound() {
        org.mockito.Mockito.doNothing().when(scopeContentAccessGate)
                .checkScopeContentAccess(USER_ID, TEAM_ID, "TEAM");
        org.mockito.BDDMockito.given(recordRepository.findByIdAndTeamId(CHART_ID, TEAM_ID))
                .willReturn(Optional.empty());
        assertThatThrownBy(() -> formulaService.listFormulas(TEAM_ID, CHART_ID, USER_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(t -> assertThat(((BusinessException) t).getErrorCode())
                        .isEqualTo(ChartErrorCode.CHART_NOT_FOUND));
    }

    @Test
    @DisplayName("管理者専用の書き込み（応答に中身を返す）: 管理者ロールだけ残って上限を越える人は拒否し、何も書かない")
    void roleOnlyAdminWriteIsDenied() {
        org.mockito.Mockito.lenient().when(scopeContentAccessGate.isScopeAdminOrAbove(USER_ID, TEAM_ID, "TEAM"))
                .thenReturn(true);
        org.mockito.Mockito.lenient().when(scopeContentAccessGate.isBeyondTeamContentCap(USER_ID, TEAM_ID, "TEAM"))
                .thenReturn(true);
        assertThatThrownBy(() -> recordService.createChart(TEAM_ID, USER_ID, null))
                .satisfies(ChartScopeContentGateTest::assertDenied);
        assertThatThrownBy(() -> settingsService.createCustomField(TEAM_ID, USER_ID, null))
                .satisfies(ChartScopeContentGateTest::assertDenied);
        verifyNoInteractions(recordRepository, customFieldRepository);
    }
}
