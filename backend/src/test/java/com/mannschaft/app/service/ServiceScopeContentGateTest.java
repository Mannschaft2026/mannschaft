package com.mannschaft.app.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.service.repository.ServiceRecordFieldRepository;
import com.mannschaft.app.service.repository.ServiceRecordRepository;
import com.mannschaft.app.service.repository.ServiceRecordSettingsRepository;
import com.mannschaft.app.service.repository.ServiceRecordTemplateRepository;
import com.mannschaft.app.service.service.ServiceRecordExportService;
import com.mannschaft.app.service.service.ServiceRecordFieldService;
import com.mannschaft.app.service.service.ServiceRecordService;
import com.mannschaft.app.service.service.ServiceRecordTemplateService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * CMP-261124-0159 PR-W6: サービス履歴の読み取りが共通の門（親チーム上限を含む）を通ること。
 * 門が拒否したら、対象の有無を確かめる検索（存在オラクル）にも、データの取得にも進まない。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261124-0159 PR-W6 service の門")
class ServiceScopeContentGateTest {

    private static final Long TEAM_ID = 10L;
    private static final Long ORG_ID = 11L;
    private static final Long USER_ID = 30L;

    @Mock private ScopeContentAccessGate scopeContentAccessGate;
    @Mock private AccessControlService accessControlService;
    @Mock private ServiceRecordRepository recordRepository;
    @Mock private ServiceRecordFieldRepository fieldRepository;
    @Mock private ServiceRecordSettingsRepository settingsRepository;
    @Mock private ServiceRecordTemplateRepository templateRepository;

    @InjectMocks private ServiceRecordService recordService;
    @InjectMocks private ServiceRecordFieldService fieldService;
    @InjectMocks private ServiceRecordTemplateService templateService;
    @InjectMocks private ServiceRecordExportService exportService;

    @BeforeEach
    void gateDeniesTeam() {
        org.mockito.Mockito.lenient().doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .when(scopeContentAccessGate).checkScopeContentAccess(USER_ID, TEAM_ID, "TEAM");
    }

    private static void assertDenied(Throwable t) {
        assertThat(t).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) t).getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002);
    }

    @Test
    @DisplayName("記録の一覧・詳細・メンバー履歴・サマリー: 門が拒否したら何も取得せず、対象の有無も確かめない")
    void recordReads() {
        assertThatThrownBy(() -> recordService.listRecords(TEAM_ID, USER_ID, null, null, null, null, null, null,
                null, Pageable.unpaged())).satisfies(ServiceScopeContentGateTest::assertDenied);
        assertThatThrownBy(() -> recordService.getRecord(TEAM_ID, 1L, USER_ID))
                .satisfies(ServiceScopeContentGateTest::assertDenied);
        assertThatThrownBy(() -> recordService.getMemberHistory(TEAM_ID, 2L, USER_ID, Pageable.unpaged()))
                .satisfies(ServiceScopeContentGateTest::assertDenied);
        assertThatThrownBy(() -> recordService.getMemberSummary(TEAM_ID, 2L, USER_ID, 6))
                .satisfies(ServiceScopeContentGateTest::assertDenied);
        verifyNoInteractions(recordRepository);
        verify(accessControlService, never()).checkMembership(any(), any(), any());
    }

    @Test
    @DisplayName("項目一覧・機能設定: 門が拒否したら何も取得しない（機能設定の初期行も作らない）")
    void fieldReads() {
        assertThatThrownBy(() -> fieldService.listFields(TEAM_ID, USER_ID))
                .satisfies(ServiceScopeContentGateTest::assertDenied);
        assertThatThrownBy(() -> fieldService.getSettings(TEAM_ID, USER_ID))
                .satisfies(ServiceScopeContentGateTest::assertDenied);
        verifyNoInteractions(fieldRepository, settingsRepository);
    }

    @Test
    @DisplayName("テンプレートの詳細・一覧: 門が拒否したら何も取得せず、対象の有無も確かめない")
    void templateReads() {
        assertThatThrownBy(() -> templateService.getTeamTemplate(TEAM_ID, 1L, USER_ID))
                .satisfies(ServiceScopeContentGateTest::assertDenied);
        assertThatThrownBy(() -> templateService.listTeamTemplates(TEAM_ID, null, USER_ID))
                .satisfies(ServiceScopeContentGateTest::assertDenied);
        verifyNoInteractions(templateRepository);
    }

    @Test
    @DisplayName("チームテンプレート一覧に組織テンプレートを併載する場合、組織側も門を通る")
    void orgTemplatesAlsoGated() {
        org.mockito.Mockito.doNothing().when(scopeContentAccessGate)
                .checkScopeContentAccess(USER_ID, TEAM_ID, "TEAM");
        doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .when(scopeContentAccessGate).checkScopeContentAccess(USER_ID, ORG_ID, "ORGANIZATION");
        assertThatThrownBy(() -> templateService.listTeamTemplates(TEAM_ID, ORG_ID, USER_ID))
                .satisfies(ServiceScopeContentGateTest::assertDenied);
        assertThatThrownBy(() -> templateService.listOrgTemplates(ORG_ID, USER_ID))
                .satisfies(ServiceScopeContentGateTest::assertDenied);
        verifyNoInteractions(templateRepository);
    }

    @Test
    @DisplayName("CSV エクスポート: 門が拒否したら記録を取得しない")
    void export() {
        assertThatThrownBy(() -> exportService.exportOrNull(TEAM_ID, USER_ID, null, null, null))
                .satisfies(ServiceScopeContentGateTest::assertDenied);
        assertThatThrownBy(() -> exportService.writeCsv(TEAM_ID, USER_ID, null, null, null,
                new java.io.ByteArrayOutputStream())).satisfies(ServiceScopeContentGateTest::assertDenied);
        verifyNoInteractions(recordRepository);
    }

    @Test
    @DisplayName("管理者専用の書き込み（応答に中身を返す）: 管理者ロールだけ残って上限を越える人は拒否し、何も書かない")
    void roleOnlyAdminWriteIsDenied() {
        org.mockito.Mockito.lenient().when(scopeContentAccessGate.isScopeAdminOrAbove(USER_ID, TEAM_ID, "TEAM"))
                .thenReturn(true);
        org.mockito.Mockito.lenient().when(scopeContentAccessGate.isBeyondTeamContentCap(USER_ID, TEAM_ID, "TEAM"))
                .thenReturn(true);
        assertThatThrownBy(() -> recordService.createRecord(TEAM_ID, USER_ID, null))
                .satisfies(ServiceScopeContentGateTest::assertDenied);
        assertThatThrownBy(() -> fieldService.createField(TEAM_ID, USER_ID, null))
                .satisfies(ServiceScopeContentGateTest::assertDenied);
        assertThatThrownBy(() -> templateService.createTeamTemplate(TEAM_ID, USER_ID, null))
                .satisfies(ServiceScopeContentGateTest::assertDenied);
        verifyNoInteractions(recordRepository, fieldRepository, templateRepository);
    }
}
