package com.mannschaft.app.forms;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.forms.entity.FormSubmissionEntity;
import com.mannschaft.app.forms.entity.FormSubmissionValueEntity;
import com.mannschaft.app.forms.entity.FormTemplateEntity;
import com.mannschaft.app.forms.entity.FormTemplateFieldEntity;
import com.mannschaft.app.forms.repository.FormSubmissionRepository;
import com.mannschaft.app.forms.repository.FormSubmissionValueRepository;
import com.mannschaft.app.forms.repository.FormTemplateFieldRepository;
import com.mannschaft.app.forms.repository.FormTemplateRepository;
import com.mannschaft.app.forms.service.FormCsvExportService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;

/**
 * {@link FormCsvExportService} の単体テスト（F05.7 Phase 11 第四陣 4-B）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("FormCsvExportService 単体テスト")
class FormCsvExportServiceTest {

    @Mock private FormTemplateRepository templateRepository;
    @Mock private FormTemplateFieldRepository fieldRepository;
    @Mock private FormSubmissionRepository submissionRepository;
    @Mock private FormSubmissionValueRepository valueRepository;
    @Mock private AuditLogService auditLogService;
    @Mock private AccessControlService accessControlService;
    @Mock private com.mannschaft.app.common.ScopeContentAccessGate scopeContentAccessGate;

    @InjectMocks
    private FormCsvExportService csvExportService;

    private FormTemplateEntity template() {
        return FormTemplateEntity.builder()
                .scopeType("teams").scopeId(7L)
                .name("入会申込書").createdBy(1L).build();
    }

    private FormTemplateFieldEntity field(String key, String label, FormFieldType type) {
        return FormTemplateFieldEntity.builder()
                .templateId(100L).fieldKey(key).fieldLabel(label).fieldType(type)
                .sortOrder(0).build();
    }

    @Test
    @DisplayName("提出 0 件でもヘッダー行だけが返る")
    void exportCsv_Empty() {
        given(templateRepository.findByIdAndScopeTypeAndScopeId(anyLong(), anyString(), anyLong()))
                .willReturn(Optional.of(template()));
        given(fieldRepository.findByTemplateIdOrderBySortOrderAsc(anyLong()))
                .willReturn(List.of(field("name", "氏名", FormFieldType.TEXT)));
        given(submissionRepository.findByTemplateIdOrderByCreatedAtDesc(anyLong()))
                .willReturn(List.of());

        String csv = csvExportService.exportSubmissionsCsv("teams", 7L, 100L, 1L);

        assertThat(csv).startsWith("提出ID,提出者ID,ステータス,提出日時,氏名");
        assertThat(csv.lines().count()).isEqualTo(1L);
        verifyNoInteractions(valueRepository);
        verify(auditLogService).record(eq("FORM_SUBMISSIONS_CSV_EXPORTED"), eq(1L), isNull(), eq(7L), isNull(), isNull(), isNull(), isNull(), contains("\"rowCount\":0"));
    }

    @Test
    @DisplayName("CSV インジェクション対象の値はシングルクオートで先頭エスケープされる")
    void exportCsv_CsvInjectionEscape() {
        FormSubmissionEntity submission = FormSubmissionEntity.builder()
                .templateId(100L).scopeType("teams").scopeId(7L)
                .submittedBy(10L).build();
        submission.submit();
        FormSubmissionValueEntity value = FormSubmissionValueEntity.builder()
                .submissionId(200L).fieldKey("formula").fieldType(FormFieldType.TEXT)
                .textValue("=cmd|'/C calc'!A1").build();

        given(templateRepository.findByIdAndScopeTypeAndScopeId(anyLong(), anyString(), anyLong()))
                .willReturn(Optional.of(template()));
        given(fieldRepository.findByTemplateIdOrderBySortOrderAsc(anyLong()))
                .willReturn(List.of(field("formula", "計算式", FormFieldType.TEXT)));
        given(submissionRepository.findByTemplateIdOrderByCreatedAtDesc(anyLong()))
                .willReturn(List.of(submission));
        ReflectionTestUtils.setField(submission, "id", 200L);
        given(valueRepository.findBySubmissionIdInOrderByIdAsc(List.of(200L))).willReturn(List.of(value));

        String csv = csvExportService.exportSubmissionsCsv("teams", 7L, 100L, 1L);

        // CSV インジェクション対策: 先頭が = の値は ' で先頭エスケープされる（RFC 4180 準拠）。
        // 値そのものに , や " を含まないため、ダブルクオート囲みは行われない（設計書 §6 / FormCsvExportService.escapeCell）。
        // 期待: 値部分が '=cmd|'/C calc'!A1 になる
        assertThat(csv).contains("'=cmd|'/C calc'!A1");
        assertThat(csv).doesNotContain("\"'=cmd|");
        verify(valueRepository).findBySubmissionIdInOrderByIdAsc(List.of(200L));
        verifyNoMoreInteractions(valueRepository);
    }

    @Test
    @DisplayName("複数提出の値を一括取得し、行順と重複キーの後勝ちを維持する")
    void exportCsv_BatchesValuesAndPreservesRows() {
        FormSubmissionEntity first = FormSubmissionEntity.builder()
                .templateId(100L).scopeType("teams").scopeId(7L).submittedBy(10L).build();
        FormSubmissionEntity second = FormSubmissionEntity.builder()
                .templateId(100L).scopeType("teams").scopeId(7L).submittedBy(11L).build();
        ReflectionTestUtils.setField(first, "id", 200L);
        ReflectionTestUtils.setField(second, "id", 201L);
        FormSubmissionValueEntity oldValue = FormSubmissionValueEntity.builder()
                .submissionId(200L).fieldKey("name").fieldType(FormFieldType.TEXT).textValue("old").build();
        FormSubmissionValueEntity newValue = FormSubmissionValueEntity.builder()
                .submissionId(200L).fieldKey("name").fieldType(FormFieldType.TEXT).textValue("=new,\"x\"").build();
        FormSubmissionValueEntity otherValue = FormSubmissionValueEntity.builder()
                .submissionId(201L).fieldKey("name").fieldType(FormFieldType.TEXT).textValue("other").build();
        given(templateRepository.findByIdAndScopeTypeAndScopeId(100L, "teams", 7L))
                .willReturn(Optional.of(template()));
        given(fieldRepository.findByTemplateIdOrderBySortOrderAsc(100L))
                .willReturn(List.of(field("label", "表示のみ", FormFieldType.LABEL),
                        field("name", "氏名", FormFieldType.TEXT)));
        given(submissionRepository.findByTemplateIdOrderByCreatedAtDesc(100L)).willReturn(List.of(first, second));
        given(valueRepository.findBySubmissionIdInOrderByIdAsc(List.of(200L, 201L)))
                .willReturn(List.of(oldValue, otherValue, newValue));

        String csv = csvExportService.exportSubmissionsCsv("teams", 7L, 100L, 1L);

        assertThat(csv).isEqualTo("提出ID,提出者ID,ステータス,提出日時,氏名\r\n"
                + "200,10,DRAFT,,\"'=new,\"\"x\"\"\"\r\n"
                + "201,11,DRAFT,,other\r\n");
        var order = inOrder(valueRepository, auditLogService);
        order.verify(valueRepository).findBySubmissionIdInOrderByIdAsc(List.of(200L, 201L));
        order.verify(auditLogService).record(eq("FORM_SUBMISSIONS_CSV_EXPORTED"), eq(1L), isNull(), eq(7L),
                isNull(), isNull(), isNull(), isNull(), contains("\"rowCount\":2"));
        verifyNoMoreInteractions(valueRepository);
    }

    @Test
    @DisplayName("テンプレートが見つからない場合は TEMPLATE_NOT_FOUND")
    void exportCsv_TemplateNotFound() {
        given(templateRepository.findByIdAndScopeTypeAndScopeId(anyLong(), anyString(), anyLong()))
                .willReturn(Optional.empty());

        assertThatThrownBy(() -> csvExportService.exportSubmissionsCsv("teams", 7L, 100L, 1L))
                .isInstanceOf(BusinessException.class);
    }
}
