package com.mannschaft.app.chart;

import com.mannschaft.app.chart.dto.CreateCustomFieldRequest;
import com.mannschaft.app.chart.dto.CreateRecordTemplateRequest;
import com.mannschaft.app.chart.dto.CustomFieldResponse;
import com.mannschaft.app.chart.entity.ChartCustomFieldEntity;
import com.mannschaft.app.chart.entity.ChartRecordTemplateEntity;
import com.mannschaft.app.chart.repository.ChartCustomFieldRepository;
import com.mannschaft.app.chart.repository.ChartCustomValueRepository;
import com.mannschaft.app.chart.repository.ChartRecordRepository;
import com.mannschaft.app.chart.repository.ChartRecordTemplateRepository;
import com.mannschaft.app.chart.repository.ChartSectionSettingRepository;
import com.mannschaft.app.chart.service.ChartSettingsService;
import com.mannschaft.app.chart.service.ChartAccessAuthorizer;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
@DisplayName("ChartSettingsService 単体テスト")
class ChartSettingsServiceTest {

    @Mock private ChartSectionSettingRepository sectionSettingRepository;
    @Mock private ChartCustomFieldRepository customFieldRepository;
    @Mock private ChartCustomValueRepository customValueRepository;
    @Mock private ChartRecordRepository recordRepository;
    @Mock private ChartRecordTemplateRepository recordTemplateRepository;
    @Mock private ChartMapper chartMapper;
    @Mock private AccessControlService accessControlService;
    @Mock private ChartAccessAuthorizer chartAccessAuthorizer;
    @Mock private ScopeContentAccessGate scopeContentAccessGate;

    @org.junit.jupiter.api.BeforeEach
    void delegateScopeContentAccessGate() {
        com.mannschaft.app.support.test.ScopeContentAccessGateDelegation.delegateTo(scopeContentAccessGate, accessControlService);
    }


    @InjectMocks
    private ChartSettingsService service;

    private static final Long TEAM_ID = 1L;
    private static final Long USER_ID = 100L;

    @Nested
    @DisplayName("createCustomField")
    class CreateCustomField {
        @Test
        @DisplayName("異常系: カスタムフィールド上限超過でCHART_012例外")
        void 作成_上限超過_例外() {
            given(customFieldRepository.countByTeamIdAndIsActiveTrue(TEAM_ID)).willReturn(5L);
            CreateCustomFieldRequest request = new CreateCustomFieldRequest("新フィールド", "TEXT", null, null);

            assertThatThrownBy(() -> service.createCustomField(TEAM_ID, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("CHART_012"));
        }

        @Test
        @DisplayName("正常系: カスタムフィールドが作成される")
        void 作成_正常_保存() {
            given(customFieldRepository.countByTeamIdAndIsActiveTrue(TEAM_ID)).willReturn(0L);
            CreateCustomFieldRequest request = new CreateCustomFieldRequest("テスト", "TEXT", null, null);
            ChartCustomFieldEntity saved = ChartCustomFieldEntity.builder()
                    .teamId(TEAM_ID).fieldName("テスト").fieldType("TEXT").build();
            given(customFieldRepository.save(any())).willReturn(saved);
            given(chartMapper.toCustomFieldResponse(saved)).willReturn(
                    new CustomFieldResponse(null, null, null, null, null, null));

            CustomFieldResponse result = service.createCustomField(TEAM_ID, USER_ID, request);
            assertThat(result).isNotNull();
        }
    }

    @Nested
    @DisplayName("deactivateCustomField")
    class DeactivateCustomField {
        @Test
        @DisplayName("異常系: フィールド不在でCHART_004例外")
        void 無効化_不在_例外() {
            given(customFieldRepository.findByIdAndTeamId(99L, TEAM_ID)).willReturn(Optional.empty());
            assertThatThrownBy(() -> service.deactivateCustomField(TEAM_ID, 99L, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("CHART_004"));
        }
    }

    @Nested
    @DisplayName("createRecordTemplate")
    class CreateRecordTemplate {
        @Test
        @DisplayName("異常系: テンプレート上限超過でCHART_014例外")
        void 作成_上限超過_例外() {
            given(recordTemplateRepository.countByTeamId(TEAM_ID)).willReturn(20L);
            CreateRecordTemplateRequest request = new CreateRecordTemplateRequest("テンプレート", null, null, null, null, null);

            assertThatThrownBy(() -> service.createRecordTemplate(TEAM_ID, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("CHART_014"));
        }
    }

    @Nested
    @DisplayName("deleteRecordTemplate")
    class DeleteRecordTemplate {
        @Test
        @DisplayName("異常系: テンプレート不在でCHART_006例外")
        void 削除_不在_例外() {
            given(recordTemplateRepository.findByIdAndTeamId(99L, TEAM_ID)).willReturn(Optional.empty());
            assertThatThrownBy(() -> service.deleteRecordTemplate(TEAM_ID, 99L, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("CHART_006"));
        }

        @Test
        @DisplayName("正常系: テンプレートが物理削除される")
        void 削除_正常_物理削除() {
            ChartRecordTemplateEntity entity = ChartRecordTemplateEntity.builder()
                    .teamId(TEAM_ID).templateName("テスト").build();
            given(recordTemplateRepository.findByIdAndTeamId(10L, TEAM_ID)).willReturn(Optional.of(entity));
            service.deleteRecordTemplate(TEAM_ID, 10L, USER_ID);
            verify(recordTemplateRepository).delete(entity);
        }
    }

    /**
     * CMP-261205-2113: 経過グラフ（数値のカスタム値）は管理経路。設定の GET 3 本は挙動を変えずに共通の門へ移す
     * （テンプレートを ADMIN のみに締めるかは別 CMP。M-4）。
     */
    @Nested
    @DisplayName("読み取りの認可（CMP-261205-2113）")
    class ReadAuthorization {

        private void assertForbidden(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
            assertThatThrownBy(call)
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));
        }

        @Test
        @DisplayName("経過グラフは管理権限が無ければ 403 で、カスタム値を引かない")
        void 経過グラフ_管理権限なし_403() {
            org.mockito.BDDMockito.willThrow(new BusinessException(CommonErrorCode.COMMON_002))
                    .given(chartAccessAuthorizer).requireManage(USER_ID, TEAM_ID);
            assertForbidden(() -> service.getProgressData(TEAM_ID, 200L, USER_ID, null, null, null));
            org.mockito.Mockito.verifyNoInteractions(customFieldRepository, customValueRepository, recordRepository);
        }

        @Test
        @DisplayName("設定の GET 3 本は共通の門で中身の読み取りを確かめ、拒否なら設定を引かない")
        void 設定GET_門で判定() {
            org.mockito.BDDMockito.willThrow(new BusinessException(CommonErrorCode.COMMON_002))
                    .given(scopeContentAccessGate).checkScopeContentAccess(USER_ID, TEAM_ID, "TEAM");
            assertForbidden(() -> service.getSectionSettings(TEAM_ID, USER_ID));
            assertForbidden(() -> service.listCustomFields(TEAM_ID, USER_ID));
            assertForbidden(() -> service.listRecordTemplates(TEAM_ID, USER_ID));
            org.mockito.Mockito.verifyNoInteractions(sectionSettingRepository, customFieldRepository,
                    recordTemplateRepository, accessControlService);
        }
    }
}
