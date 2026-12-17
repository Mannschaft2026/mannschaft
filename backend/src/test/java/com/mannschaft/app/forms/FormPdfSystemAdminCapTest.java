package com.mannschaft.app.forms;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.MembersOnlyTeamQuery;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.pdf.PdfGeneratorService;
import com.mannschaft.app.common.storage.StorageService;
import com.mannschaft.app.common.storage.acl.StorageAccessService;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.forms.dto.FormPdfGenerateResponse;
import com.mannschaft.app.forms.entity.FormSubmissionEntity;
import com.mannschaft.app.forms.entity.FormTemplateEntity;
import com.mannschaft.app.forms.repository.FormSubmissionRepository;
import com.mannschaft.app.forms.repository.FormSubmissionValueRepository;
import com.mannschaft.app.forms.repository.FormTemplateFieldRepository;
import com.mannschaft.app.forms.repository.FormTemplateRepository;
import com.mannschaft.app.forms.service.FormPdfService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * CMP-261124-0159 PR-SA 回帰: フォーム PDF 生成（要求のメソッドは POST）で、既存の認可（提出者本人・テンプレート作成者・管理者）を
 * 通過する SYSTEM_ADMIN の生成を維持し、それ以外へ広げないこと（F00 §20.2 規則 6）。実物の共通の門を使い、POST の要求下で検証する。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("CMP-261124-0159 PR-SA: フォーム PDF 生成の SYSTEM_ADMIN の既存認可を維持する")
class FormPdfSystemAdminCapTest {

    private static final Long TEAM_ID = 7L;
    private static final Long USER = 10L;

    @Mock private FormSubmissionRepository submissionRepository;
    @Mock private FormSubmissionValueRepository valueRepository;
    @Mock private FormTemplateRepository templateRepository;
    @Mock private FormTemplateFieldRepository fieldRepository;
    @Mock private PdfGeneratorService pdfGeneratorService;
    @Mock private StorageService storageService;
    @Mock private StorageAclService storageAclService;
    @Mock private StorageAccessService storageAccessService;
    @Mock private AuditLogService auditLogService;
    @Mock private AccessControlService accessControlService;
    @Mock private ScopeContentAccessGate scopeContentAccessGate;
    @Mock private MembersOnlyTeamQuery membersOnlyTeamQuery;

    @InjectMocks
    private FormPdfService formPdfService;

    private FormSubmissionEntity submission;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(formPdfService, "scopeContentAccessGate",
                new ScopeContentAccessGate(accessControlService, membersOnlyTeamQuery));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(
                new MockHttpServletRequest("POST", "/api/v1/teams/7/forms/submissions/200/pdf")));
        submission = FormSubmissionEntity.builder().templateId(100L).scopeType("teams").scopeId(TEAM_ID)
                .submittedBy(USER).build();
        submission.submit();
        given(submissionRepository.findByIdForUpdate(anyLong())).willReturn(Optional.of(submission));
        given(templateRepository.findById(anyLong())).willReturn(Optional.of(FormTemplateEntity.builder()
                .scopeType("teams").scopeId(TEAM_ID).name("入会申込書").createdBy(99L).build()));
        given(fieldRepository.findByTemplateIdOrderBySortOrderAsc(any())).willReturn(List.of());
        given(valueRepository.findBySubmissionId(anyLong())).willReturn(List.of());
        given(pdfGeneratorService.generateFromTemplate(anyString(), any(Map.class))).willReturn(new byte[]{1});
        given(submissionRepository.save(any())).willReturn(submission);
        // 非公開チームで正式メンバー未満
        given(membersOnlyTeamQuery.findMembersOnlyTeamIds(anyCollection())).willReturn(Set.of(TEAM_ID));
        given(accessControlService.isRegularMemberOrAbove(anyLong(), anyLong(), anyString())).willReturn(false);
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    @DisplayName("提出者本人の SYSTEM_ADMIN は POST でも従来どおり PDF を生成できる")
    void 提出者本人のSYSTEM_ADMINは生成できる() {
        given(accessControlService.isSystemAdmin(USER)).willReturn(true);

        FormPdfGenerateResponse response = formPdfService.generatePdf("teams", TEAM_ID, 200L, USER);

        assertThat(response.getSubmissionId()).isEqualTo(200L);
    }

    @Test
    @DisplayName("提出者本人でも SYSTEM_ADMIN でなければ上限で拒否（PDF_ACCESS_DENIED）")
    void SYSTEM_ADMINでない提出者は拒否() {
        given(accessControlService.isSystemAdmin(USER)).willReturn(false);

        assertThatThrownBy(() -> formPdfService.generatePdf("teams", TEAM_ID, 200L, USER))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getErrorCode()).isEqualTo(FormErrorCode.PDF_ACCESS_DENIED));
        verify(storageService, never()).upload(anyString(), any(byte[].class), anyString());
    }

    @Test
    @DisplayName("提出者・作成者・管理者のいずれでもない SYSTEM_ADMIN には広げない（PDF_ACCESS_DENIED）")
    void 既存の認可を通らないSYSTEM_ADMINは拒否() {
        Long other = 55L;
        given(accessControlService.isSystemAdmin(other)).willReturn(true);
        given(accessControlService.isAdminOrAbove(other, TEAM_ID, "TEAM")).willReturn(false);

        assertThatThrownBy(() -> formPdfService.generatePdf("teams", TEAM_ID, 200L, other))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getErrorCode()).isEqualTo(FormErrorCode.PDF_ACCESS_DENIED));
        verify(storageService, never()).upload(anyString(), any(byte[].class), anyString());
    }
}
