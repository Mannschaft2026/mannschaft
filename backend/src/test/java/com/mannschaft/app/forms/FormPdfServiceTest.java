package com.mannschaft.app.forms;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.common.MembersOnlyTeamQuery;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.pdf.PdfGeneratorService;
import com.mannschaft.app.common.storage.StorageService;
import com.mannschaft.app.common.storage.StorageErrorCode;
import com.mannschaft.app.common.storage.acl.StorageAccessService;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.forms.dto.FormPdfDownloadUrlResponse;
import com.mannschaft.app.forms.dto.FormPdfGenerateResponse;
import com.mannschaft.app.forms.entity.FormSubmissionEntity;
import com.mannschaft.app.forms.entity.FormTemplateEntity;
import com.mannschaft.app.forms.repository.FormSubmissionRepository;
import com.mannschaft.app.forms.repository.FormSubmissionValueRepository;
import com.mannschaft.app.forms.repository.FormTemplateFieldRepository;
import com.mannschaft.app.forms.repository.FormTemplateRepository;
import com.mannschaft.app.forms.service.FormPdfService;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link FormPdfService} の単体テスト（F05.7 Phase 11 第四陣 4-B・CMP-261226-1705）。
 *
 * <p>認可は提出詳細 API とそろえる: 非在籍は 403 COMMON_002、在籍していても提出者本人でも ADMIN / DEPUTY_ADMIN でも
 * なければ 404 FORM_002（テンプレート作成者を特別扱いしない）。在籍の判定は共通の門
 * {@link ScopeContentAccessGate} を実物で組み、その下の {@link AccessControlService}・{@link MembersOnlyTeamQuery} を
 * モックで表す（公開チーム＝上限なし）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("FormPdfService 単体テスト")
class FormPdfServiceTest {

    private static final Long TEAM_ID = 7L;
    private static final Long SUBMITTER = 10L;
    private static final Long CREATOR = 99L;
    private static final Long OTHER_MEMBER = 55L;
    private static final Long OUTSIDER = 77L;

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
    @Mock private MembersOnlyTeamQuery membersOnlyTeamQuery;

    @Mock private ScopeContentAccessGate scopeContentAccessGate;

    @InjectMocks
    private FormPdfService formPdfService;

    @BeforeEach
    void wireRealGate() {
        ReflectionTestUtils.setField(formPdfService, "scopeContentAccessGate",
                new ScopeContentAccessGate(accessControlService, membersOnlyTeamQuery));
        // 在籍者（提出者・作成者・他の一般メンバー）。OUTSIDER は在籍しない（既定の false）。
        for (Long member : List.of(SUBMITTER, CREATOR, OTHER_MEMBER)) {
            lenient().when(accessControlService.isMember(member, TEAM_ID, "TEAM")).thenReturn(true);
        }
    }

    private FormSubmissionEntity submittedSubmission(Long submitter) {
        FormSubmissionEntity e = FormSubmissionEntity.builder()
                .templateId(100L).scopeType("teams").scopeId(TEAM_ID)
                .submittedBy(submitter).build();
        e.submit();
        return e;
    }

    private FormTemplateEntity template(Long creator) {
        return FormTemplateEntity.builder()
                .scopeType("teams").scopeId(TEAM_ID)
                .name("入会申込書").createdBy(creator).build();
    }

    private void stubGenerationPath(FormSubmissionEntity submission) {
        lenient().when(templateRepository.findById(anyLong())).thenReturn(Optional.of(template(CREATOR)));
        // BaseEntity#id は @GeneratedValue で未 save なら null。anyLong() は null にマッチしないため any() を使う
        lenient().when(fieldRepository.findByTemplateIdOrderBySortOrderAsc(any())).thenReturn(List.of());
        lenient().when(valueRepository.findBySubmissionId(anyLong())).thenReturn(List.of());
        lenient().when(pdfGeneratorService.generateFromTemplate(anyString(), any(Map.class))).thenReturn(new byte[]{1});
        lenient().when(submissionRepository.save(any())).thenReturn(submission);
    }

    private static void assertCode(ThrowingCallable call, ErrorCode expected) {
        assertThatThrownBy(call).isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getErrorCode()).isEqualTo(expected));
    }

    /** AC-13: 拒否時は描画・保存・ACL 登録・署名 URL 発行・監査ログのいずれも呼ばない。 */
    private void assertNoSideEffects() {
        verifyNoInteractions(pdfGeneratorService, storageService, storageAclService, storageAccessService, auditLogService);
        verify(submissionRepository, never()).save(any());
    }

    // ── 生成 ──

    @Test
    @DisplayName("AC-1（回帰ガード）: 提出者本人による PDF 生成は成功し pdfFileKey が記録される")
    void generatePdf_BySubmitter_Success() {
        FormSubmissionEntity submission = submittedSubmission(SUBMITTER);
        given(submissionRepository.findByIdForUpdate(anyLong())).willReturn(Optional.of(submission));
        stubGenerationPath(submission);

        FormPdfGenerateResponse response = formPdfService.generatePdf("teams", TEAM_ID, 200L, SUBMITTER);

        assertThat(response.getPdfFileKey()).startsWith("forms/teams/7/submissions/200/");
        assertThat(submission.getPdfFileKey()).isEqualTo(response.getPdfFileKey());
        verify(storageService).upload(anyString(), any(byte[].class), anyString());
        verify(storageAclService).registerPending(anyString(), anyLong(), any(),
                anyString(), any(Duration.class), any());
        verify(storageAclService).claimPending(anyString(), anyLong(), any(), any(), any());
    }

    @Test
    @DisplayName("AC-2（回帰ガード）: 在籍の ADMIN・DEPUTY_ADMIN は他人の提出でも PDF を生成できる")
    void generatePdf_ByAdmin_Success() {
        Long admin = 30L;
        FormSubmissionEntity submission = submittedSubmission(SUBMITTER);
        given(submissionRepository.findByIdForUpdate(anyLong())).willReturn(Optional.of(submission));
        stubGenerationPath(submission);
        lenient().when(accessControlService.isMember(admin, TEAM_ID, "TEAM")).thenReturn(true);
        given(accessControlService.isAdminOrAbove(admin, TEAM_ID, "TEAM")).willReturn(true);

        FormPdfGenerateResponse response = formPdfService.generatePdf("teams", TEAM_ID, 200L, admin);

        assertThat(response.getSubmissionId()).isEqualTo(200L);
    }

    @Test
    @DisplayName("AC-3・AC-13: テンプレート作成者でも提出者でも管理者でもない在籍者は 404 FORM_002（作成者を特別扱いしない）で副作用なし")
    void generatePdf_ByCreatorOnly_NotFound() {
        FormSubmissionEntity submission = submittedSubmission(SUBMITTER);
        given(submissionRepository.findByIdForUpdate(anyLong())).willReturn(Optional.of(submission));
        stubGenerationPath(submission);

        assertCode(() -> formPdfService.generatePdf("teams", TEAM_ID, 200L, CREATOR),
                FormErrorCode.SUBMISSION_NOT_FOUND);
        assertNoSideEffects();
    }

    @Test
    @DisplayName("AC-4・AC-13: 在籍の他人 MEMBER は 404 FORM_002 で副作用なし")
    void generatePdf_UnrelatedMember_NotFound() {
        FormSubmissionEntity submission = submittedSubmission(SUBMITTER);
        given(submissionRepository.findByIdForUpdate(anyLong())).willReturn(Optional.of(submission));
        stubGenerationPath(submission);

        assertCode(() -> formPdfService.generatePdf("teams", TEAM_ID, 200L, OTHER_MEMBER),
                FormErrorCode.SUBMISSION_NOT_FOUND);
        assertNoSideEffects();
    }

    @Test
    @DisplayName("AC-5・AC-13: 在籍しない人は 403 COMMON_002 で副作用なし（テンプレートも読まない）")
    void generatePdf_NonMember_Forbidden() {
        FormSubmissionEntity submission = submittedSubmission(SUBMITTER);
        given(submissionRepository.findByIdForUpdate(anyLong())).willReturn(Optional.of(submission));
        stubGenerationPath(submission);

        assertCode(() -> formPdfService.generatePdf("teams", TEAM_ID, 200L, OUTSIDER), CommonErrorCode.COMMON_002);
        assertNoSideEffects();
        verify(templateRepository, never()).findById(any());
    }

    @Test
    @DisplayName("AC-5・AC-13: 退会した提出者本人（在籍しない）は自分の提出でも 403 COMMON_002 で副作用なし")
    void generatePdf_LeftSubmitter_Forbidden() {
        FormSubmissionEntity submission = submittedSubmission(OUTSIDER);
        given(submissionRepository.findByIdForUpdate(anyLong())).willReturn(Optional.of(submission));
        stubGenerationPath(submission);

        assertCode(() -> formPdfService.generatePdf("teams", TEAM_ID, 200L, OUTSIDER), CommonErrorCode.COMMON_002);
        assertNoSideEffects();
    }

    @Test
    @DisplayName("AC-6（回帰ガード）: URL と別スコープの提出は 404 FORM_002 で、認可より先に拒否する")
    void generatePdf_OtherScope_NotFound() {
        FormSubmissionEntity submission = submittedSubmission(SUBMITTER);
        given(submissionRepository.findByIdForUpdate(anyLong())).willReturn(Optional.of(submission));

        assertCode(() -> formPdfService.generatePdf("organizations", TEAM_ID, 200L, SUBMITTER),
                FormErrorCode.SUBMISSION_NOT_FOUND);
        assertNoSideEffects();
    }

    @Test
    @DisplayName("PDF 再生成は旧 ACL を同一 binding で解放する")
    void generatePdf_ReplacesPreviousPdfAndReleasesItsAcl() {
        FormSubmissionEntity submission = submittedSubmission(SUBMITTER);
        submission.setPdfFileKey("forms/teams/7/submissions/200/form_200_old.pdf");
        given(submissionRepository.findByIdForUpdate(200L)).willReturn(Optional.of(submission));
        stubGenerationPath(submission);

        formPdfService.generatePdf("teams", TEAM_ID, 200L, SUBMITTER);

        verify(storageAclService).releaseClaimed(
                "forms/teams/7/submissions/200/form_200_old.pdf",
                new com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding(
                        "FORM_SUBMISSION_PDF", "200"));
    }

    @Test
    @DisplayName("AC-9（回帰ガード）: 本人の DRAFT は 409 FORM_015 で PDF 生成不可")
    void generatePdf_DraftStatus_Throws() {
        FormSubmissionEntity draft = FormSubmissionEntity.builder()
                .templateId(100L).scopeType("teams").scopeId(TEAM_ID).submittedBy(SUBMITTER).build();
        given(submissionRepository.findByIdForUpdate(anyLong())).willReturn(Optional.of(draft));

        assertCode(() -> formPdfService.generatePdf("teams", TEAM_ID, 200L, SUBMITTER),
                FormErrorCode.PDF_GENERATION_NOT_ALLOWED);
        assertNoSideEffects();
    }

    @Test
    @DisplayName("AC-9・AC-13: 他人の DRAFT は（作成者でも）404 FORM_002。状態の検査は認可の後（409 で状態を漏らさない）")
    void generatePdf_OthersDraft_NotFound() {
        FormSubmissionEntity draft = FormSubmissionEntity.builder()
                .templateId(100L).scopeType("teams").scopeId(TEAM_ID).submittedBy(SUBMITTER).build();
        given(submissionRepository.findByIdForUpdate(anyLong())).willReturn(Optional.of(draft));
        lenient().when(templateRepository.findById(anyLong())).thenReturn(Optional.of(template(CREATOR)));

        assertCode(() -> formPdfService.generatePdf("teams", TEAM_ID, 200L, CREATOR),
                FormErrorCode.SUBMISSION_NOT_FOUND);
        assertNoSideEffects();
    }

    // ── ダウンロード URL ──

    @Test
    @DisplayName("AC-11（回帰ガード）: PDF 未生成の場合、本人の download URL 取得は 409 FORM_013")
    void downloadUrl_PdfNotGenerated_Throws() {
        FormSubmissionEntity submission = submittedSubmission(SUBMITTER);
        given(submissionRepository.findById(anyLong())).willReturn(Optional.of(submission));
        lenient().when(templateRepository.findById(anyLong())).thenReturn(Optional.of(template(CREATOR)));

        assertCode(() -> formPdfService.generateDownloadUrl("teams", TEAM_ID, 200L, SUBMITTER),
                FormErrorCode.PDF_NOT_GENERATED);
        verifyNoInteractions(storageAccessService);
    }

    @Test
    @DisplayName("AC-11・AC-13: PDF 未生成でも、見られない在籍者（作成者）には 404 FORM_002（409 で状態を漏らさない）")
    void downloadUrl_PdfNotGenerated_CreatorOnly_NotFound() {
        FormSubmissionEntity submission = submittedSubmission(SUBMITTER);
        given(submissionRepository.findById(anyLong())).willReturn(Optional.of(submission));
        lenient().when(templateRepository.findById(anyLong())).thenReturn(Optional.of(template(CREATOR)));

        assertCode(() -> formPdfService.generateDownloadUrl("teams", TEAM_ID, 200L, CREATOR),
                FormErrorCode.SUBMISSION_NOT_FOUND);
        verifyNoInteractions(storageAccessService);
    }

    @Test
    @DisplayName("AC-1（回帰ガード）: PDF 生成済みの場合 Pre-signed URL を返す")
    void downloadUrl_PdfExists_ReturnsUrl() {
        FormSubmissionEntity submission = submittedSubmission(SUBMITTER);
        submission.setPdfFileKey("forms/teams/7/submissions/200/form_200_1.pdf");
        given(submissionRepository.findById(anyLong())).willReturn(Optional.of(submission));
        lenient().when(templateRepository.findById(anyLong())).thenReturn(Optional.of(template(CREATOR)));
        given(storageAccessService.generateDownloadUrl(anyString(), any(), any(), any(), any(Duration.class)))
                .willReturn("https://example.com/signed");

        FormPdfDownloadUrlResponse response =
                formPdfService.generateDownloadUrl("teams", TEAM_ID, 200L, SUBMITTER);

        assertThat(response.getDownloadUrl()).isEqualTo("https://example.com/signed");
        assertThat(response.getExpiresIn()).isEqualTo(300L);
    }

    @Test
    @DisplayName("AC-12: DL URL はテンプレートを引かない（テンプレートが論理削除されて見つからなくても本人に発行する）")
    void downloadUrl_TemplateDeleted_StillReturnsUrl() {
        FormSubmissionEntity submission = submittedSubmission(SUBMITTER);
        submission.setPdfFileKey("forms/teams/7/submissions/200/form_200_1.pdf");
        given(submissionRepository.findById(anyLong())).willReturn(Optional.of(submission));
        lenient().when(templateRepository.findById(anyLong())).thenReturn(Optional.empty());
        given(storageAccessService.generateDownloadUrl(anyString(), any(), any(), any(), any(Duration.class)))
                .willReturn("https://example.com/signed");

        FormPdfDownloadUrlResponse response =
                formPdfService.generateDownloadUrl("teams", TEAM_ID, 200L, SUBMITTER);

        assertThat(response.getDownloadUrl()).isEqualTo("https://example.com/signed");
        verify(templateRepository, never()).findById(any());
    }

    @Test
    @DisplayName("AC-3・AC-13: 生成済み PDF でも、作成者だけの在籍者には DL URL を発行せず 404 FORM_002")
    void downloadUrl_CreatorOnly_NotFound() {
        FormSubmissionEntity submission = submittedSubmission(SUBMITTER);
        submission.setPdfFileKey("forms/teams/7/submissions/200/form_200_1.pdf");
        given(submissionRepository.findById(anyLong())).willReturn(Optional.of(submission));
        lenient().when(templateRepository.findById(anyLong())).thenReturn(Optional.of(template(CREATOR)));

        assertCode(() -> formPdfService.generateDownloadUrl("teams", TEAM_ID, 200L, CREATOR),
                FormErrorCode.SUBMISSION_NOT_FOUND);
        verifyNoInteractions(storageAccessService, storageService);
    }

    @Test
    @DisplayName("AC-5・AC-13: 生成済み PDF でも、在籍しない人には DL URL を発行せず 403 COMMON_002")
    void downloadUrl_NonMember_Forbidden() {
        FormSubmissionEntity submission = submittedSubmission(SUBMITTER);
        submission.setPdfFileKey("forms/teams/7/submissions/200/form_200_1.pdf");
        given(submissionRepository.findById(anyLong())).willReturn(Optional.of(submission));
        lenient().when(templateRepository.findById(anyLong())).thenReturn(Optional.of(template(CREATOR)));

        assertCode(() -> formPdfService.generateDownloadUrl("teams", TEAM_ID, 200L, OUTSIDER),
                CommonErrorCode.COMMON_002);
        verifyNoInteractions(storageAccessService, storageService);
    }

    @Test
    @DisplayName("ACL の親または binding が一致しない PDF は URL を発行しない")
    void downloadUrl_AclMismatch_ThrowsNotFound() {
        FormSubmissionEntity submission = submittedSubmission(SUBMITTER);
        submission.setPdfFileKey("forms/teams/7/submissions/200/form_200_1.pdf");
        given(submissionRepository.findById(anyLong())).willReturn(Optional.of(submission));
        lenient().when(templateRepository.findById(anyLong())).thenReturn(Optional.of(template(CREATOR)));
        given(storageAccessService.generateDownloadUrl(anyString(), any(), any(), any(), any(Duration.class)))
                .willThrow(new BusinessException(StorageErrorCode.ACL_NOT_FOUND));

        assertThatThrownBy(() -> formPdfService.generateDownloadUrl("teams", TEAM_ID, 200L, SUBMITTER))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining(StorageErrorCode.ACL_NOT_FOUND.getMessage());
    }
}
