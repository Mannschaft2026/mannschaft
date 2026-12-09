package com.mannschaft.app.circulation;

import com.mannschaft.app.circulation.dto.AddRecipientsRequest;
import com.mannschaft.app.circulation.dto.AttachmentResponse;
import com.mannschaft.app.circulation.dto.CreateAttachmentRequest;
import com.mannschaft.app.circulation.dto.CreateDocumentRequest;
import com.mannschaft.app.circulation.dto.DocumentResponse;
import com.mannschaft.app.circulation.dto.RecipientEntry;
import com.mannschaft.app.circulation.dto.RecipientResponse;
import com.mannschaft.app.circulation.entity.CirculationAttachmentEntity;
import com.mannschaft.app.circulation.entity.CirculationDocumentEntity;
import com.mannschaft.app.circulation.entity.CirculationRecipientEntity;
import com.mannschaft.app.circulation.repository.CirculationAttachmentRepository;
import com.mannschaft.app.circulation.repository.CirculationDocumentRepository;
import com.mannschaft.app.circulation.repository.CirculationRecipientRepository;
import com.mannschaft.app.circulation.service.CirculationService;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.auth.repository.UserRepository.MemberSummary;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.storage.acl.StorageAccessService;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.MessageSource;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link CirculationService} の追加単体テスト。未テストメソッドをカバーする。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CirculationService 追加単体テスト")
class CirculationServiceAdditionalTest {

    @Mock
    private CirculationDocumentRepository documentRepository;

    @Mock
    private CirculationRecipientRepository recipientRepository;

    @Mock
    private CirculationAttachmentRepository attachmentRepository;

    @Mock
    private CirculationMapper circulationMapper;

    @Mock
    private UserRepository userRepository;

    @Mock private StorageAccessService storageAccessService;
    @Mock private StorageAclService storageAclService;
    @Mock private com.mannschaft.app.common.DomainEventPublisher domainEventPublisher;
    @Mock private AccessControlService accessControlService;

    @Mock private com.mannschaft.app.common.ScopeContentAccessGate scopeContentAccessGate;
    @Mock private ContentVisibilityChecker contentVisibilityChecker;

    /** Issue #2715 CMP-055 lot C-5/C-6: newly added i18n dependencies. */
    @Mock private com.mannschaft.app.common.i18n.UserLocaleCache userLocaleCache;
    @Mock private MessageSource messageSource;

    @InjectMocks
    private CirculationService service;

    /**
     * Issue #2715 CMP-055 lot C-5/C-6: the bare MessageSource mock would return null for
     * title/body. Return the supplied default message so existing assertions keep working.
     */
    @org.junit.jupiter.api.BeforeEach
    void stubI18nMessageSource() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(USER_ID.toString(), null, List.of()));
        org.mockito.Mockito.lenient().when(userLocaleCache.getLocales(org.mockito.ArgumentMatchers.any()))
                .thenReturn(java.util.Map.of());
        org.mockito.Mockito.lenient().when(messageSource.getMessage(
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.any()))
                .thenAnswer(inv -> inv.getArgument(2));
        org.mockito.Mockito.lenient().when(accessControlService.isMember(
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(true);
        org.mockito.Mockito.lenient().when(scopeContentAccessGate.canAccessScopeContent(
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(true);
        org.mockito.Mockito.lenient().doNothing().when(accessControlService).checkMembership(
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString());
        org.mockito.Mockito.lenient().doNothing().when(accessControlService).checkMembershipOrDescendant(
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyBoolean());
        // CMP-261206-0222: 閲覧判定（CirculationReadAccess#canRead）は可視性基盤の canView を使う。既定は閲覧可。
        org.mockito.Mockito.lenient().when(contentVisibilityChecker.canView(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(true);
        org.mockito.Mockito.lenient().when(storageAccessService.generateDownloadUrlsForList(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenReturn(java.util.Map.of());
    }

    @org.junit.jupiter.api.AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private static final Long DOCUMENT_ID = 100L;
    private static final Long SCOPE_ID = 1L;
    private static final Long USER_ID = 10L;
    private static final Long RECIPIENT_ID = 50L;
    private static final Long ATTACHMENT_ID = 60L;
    private static final String SCOPE_TYPE = "TEAM";

    private CirculationDocumentEntity createDraft() {
        return CirculationDocumentEntity.builder()
                .scopeType(SCOPE_TYPE).scopeId(SCOPE_ID).createdBy(USER_ID)
                .title("回覧テスト").body("本文").build();
    }

    private DocumentResponse mockDocResponse() {
        return DocumentResponse.builder()
                .id(DOCUMENT_ID).scopeType(SCOPE_TYPE).scopeId(SCOPE_ID).createdBy(USER_ID)
                .title("回覧テスト").body("本文").circulationMode("SIMULTANEOUS").sequentialCount(0)
                .status("DRAFT").priority("NORMAL").stampDisplayStyle("STANDARD")
                .totalRecipientCount(0).stampedCount(0).attachmentCount(0).commentCount(0)
                .build();
    }

    /** displayName を返す {@link MemberSummary} のモックを生成する。 */
    private MemberSummary memberSummary(Long id, String displayName) {
        MemberSummary ms = mock(MemberSummary.class);
        lenient().when(ms.getId()).thenReturn(id);
        lenient().when(ms.getDisplayName()).thenReturn(displayName);
        return ms;
    }

    // ========================================
    // listDocuments
    // ========================================

    @Nested
    @DisplayName("listDocuments")
    class ListDocuments {

        @Test
        @DisplayName("正常系: ステータスフィルタなしで文書一覧が返却される")
        void 文書一覧_ステータスフィルタなし_正常() {
            CirculationDocumentEntity entity = createDraft();
            Page<CirculationDocumentEntity> page = new PageImpl<>(List.of(entity));
            given(documentRepository.findReadableByScope(
                    eq(SCOPE_TYPE), eq(SCOPE_ID), any(), org.mockito.ArgumentMatchers.anyBoolean(), org.mockito.ArgumentMatchers.anyBoolean(), any())).willReturn(page);
            given(circulationMapper.toDocumentResponse(entity)).willReturn(mockDocResponse());

            Page<DocumentResponse> result = service.listDocuments(
                    SCOPE_TYPE, SCOPE_ID, null, PageRequest.of(0, 10));

            assertThat(result.getContent()).hasSize(1);
        }

        @Test
        @DisplayName("正常系: ステータスフィルタありで文書一覧が返却される")
        void 文書一覧_ステータスフィルタあり_正常() {
            CirculationDocumentEntity entity = createDraft();
            Page<CirculationDocumentEntity> page = new PageImpl<>(List.of(entity));
            given(documentRepository.findReadableByScopeAndStatus(
                    eq(SCOPE_TYPE), eq(SCOPE_ID), eq(CirculationStatus.DRAFT), any(), org.mockito.ArgumentMatchers.anyBoolean(),
                    org.mockito.ArgumentMatchers.anyBoolean(), any())).willReturn(page);
            given(circulationMapper.toDocumentResponse(entity)).willReturn(mockDocResponse());

            Page<DocumentResponse> result = service.listDocuments(
                    SCOPE_TYPE, SCOPE_ID, "DRAFT", PageRequest.of(0, 10));

            assertThat(result.getContent()).hasSize(1);
        }

        @Test
        @DisplayName("正常系: createdByName が findMemberSummaryById の displayName で充填される")
        void 文書一覧_createdByName充填_正常() {
            CirculationDocumentEntity entity = createDraft();
            Page<CirculationDocumentEntity> page = new PageImpl<>(List.of(entity));
            given(documentRepository.findReadableByScope(
                    eq(SCOPE_TYPE), eq(SCOPE_ID), any(), org.mockito.ArgumentMatchers.anyBoolean(), org.mockito.ArgumentMatchers.anyBoolean(), any())).willReturn(page);
            given(circulationMapper.toDocumentResponse(entity)).willReturn(mockDocResponse());
            MemberSummary summary = memberSummary(USER_ID, "山田太郎");
            given(userRepository.findMemberSummaryById(USER_ID)).willReturn(Optional.of(summary));

            Page<DocumentResponse> result = service.listDocuments(
                    SCOPE_TYPE, SCOPE_ID, null, PageRequest.of(0, 10));

            assertThat(result.getContent()).hasSize(1);
            assertThat(result.getContent().get(0).getCreatedByName()).isEqualTo("山田太郎");
        }

        @Test
        @DisplayName("正常系: createdBy が解決できない場合 createdByName は null")
        void 文書一覧_createdByName未解決_null() {
            CirculationDocumentEntity entity = createDraft();
            Page<CirculationDocumentEntity> page = new PageImpl<>(List.of(entity));
            given(documentRepository.findReadableByScope(
                    eq(SCOPE_TYPE), eq(SCOPE_ID), any(), org.mockito.ArgumentMatchers.anyBoolean(), org.mockito.ArgumentMatchers.anyBoolean(), any())).willReturn(page);
            given(circulationMapper.toDocumentResponse(entity)).willReturn(mockDocResponse());
            given(userRepository.findMemberSummaryById(USER_ID)).willReturn(Optional.empty());

            Page<DocumentResponse> result = service.listDocuments(
                    SCOPE_TYPE, SCOPE_ID, null, PageRequest.of(0, 10));

            assertThat(result.getContent().get(0).getCreatedByName()).isNull();
        }
    }

    // ========================================
    // getDocument - createdByName 充填
    // ========================================

    @Nested
    @DisplayName("getDocument createdByName")
    class GetDocumentCreatedByName {

        @Test
        @DisplayName("正常系: createdByName が findMemberSummaryById の displayName で充填される")
        void 文書詳細_createdByName充填_正常() {
            CirculationDocumentEntity entity = createDraft();
            given(documentRepository.findByIdAndScopeTypeAndScopeId(DOCUMENT_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(entity));
            given(circulationMapper.toDocumentResponse(entity)).willReturn(mockDocResponse());
            MemberSummary summary = memberSummary(USER_ID, "佐藤花子");
            given(userRepository.findMemberSummaryById(USER_ID)).willReturn(Optional.of(summary));

            DocumentResponse result = service.getDocument(SCOPE_TYPE, SCOPE_ID, DOCUMENT_ID);

            assertThat(result.getCreatedByName()).isEqualTo("佐藤花子");
        }
    }

    // ========================================
    // createDocument
    // ========================================

    @Nested
    @DisplayName("createDocument")
    class CreateDocument {

        @Test
        @DisplayName("正常系: 文書が作成される")
        void 文書作成_正常() {
            CreateDocumentRequest request = new CreateDocumentRequest(
                    "新文書", "本文", null, null, null, null, null, null,
                    List.of(new RecipientEntry(50L, null)), null);
            CirculationDocumentEntity saved = createDraft();
            given(documentRepository.save(any())).willReturn(saved);
            given(recipientRepository.existsByDocumentIdAndUserId(any(), eq(50L))).willReturn(false);
            given(circulationMapper.toDocumentResponse(saved)).willReturn(mockDocResponse());

            DocumentResponse result = service.createDocument(SCOPE_TYPE, SCOPE_ID, USER_ID, request);

            assertThat(result).isNotNull();
            verify(recipientRepository).save(any(CirculationRecipientEntity.class));
        }

        @Test
        @DisplayName("AC-1: HYBRIDモードでsequentialCount=NがEntityに保存される")
        void HYBRID作成_sequentialCount保存() {
            // あて先3人・N=1（先頭1人順番 + 残り2人一斉）
            CreateDocumentRequest request = new CreateDocumentRequest(
                    "HYBRID文書", "本文", "HYBRID", null, null, null, null, null,
                    List.of(new RecipientEntry(50L, 0), new RecipientEntry(51L, 1),
                            new RecipientEntry(52L, 1)),
                    1);
            given(documentRepository.save(any())).willAnswer(inv -> inv.getArgument(0));
            given(recipientRepository.existsByDocumentIdAndUserId(any(), any())).willReturn(false);
            given(circulationMapper.toDocumentResponse(any())).willReturn(mockDocResponse());

            org.mockito.ArgumentCaptor<CirculationDocumentEntity> captor =
                    org.mockito.ArgumentCaptor.forClass(CirculationDocumentEntity.class);

            service.createDocument(SCOPE_TYPE, SCOPE_ID, USER_ID, request);

            verify(documentRepository, org.mockito.Mockito.atLeastOnce()).save(captor.capture());
            assertThat(captor.getAllValues())
                    .anyMatch(e -> e.getCirculationMode() == CirculationMode.HYBRID
                            && e.getSequentialCount() == 1);
        }

        @Test
        @DisplayName("異常系: 縮退表示専用のUNKNOWNは新規作成入力として拒否される")
        void 文書作成_UNKNOWN指定_バリデーション例外() {
            CreateDocumentRequest request = new CreateDocumentRequest(
                    "新文書", "本文", "UNKNOWN", null, null, null, null, null,
                    List.of(new RecipientEntry(50L, null)), null);

            assertThatThrownBy(() -> service.createDocument(SCOPE_TYPE, SCOPE_ID, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_001));
            verifyNoInteractions(documentRepository, recipientRepository);
        }

        @Test
        @DisplayName("異常系: 重複受信者でDUPLICATE_RECIPIENT例外")
        void 文書作成_重複受信者_例外() {
            CreateDocumentRequest request = new CreateDocumentRequest(
                    "新文書", "本文", null, null, null, null, null, null,
                    List.of(new RecipientEntry(50L, null)), null);
            CirculationDocumentEntity saved = createDraft();
            given(documentRepository.save(any())).willReturn(saved);
            given(recipientRepository.existsByDocumentIdAndUserId(any(), eq(50L))).willReturn(true);

            assertThatThrownBy(() -> service.createDocument(SCOPE_TYPE, SCOPE_ID, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CirculationErrorCode.DUPLICATE_RECIPIENT));
        }

        @Test
        @DisplayName("AC-0159-17: 起票は門が読めないと判定した者（非公開チームの MEMBER 未満）を、管理者でなければ COMMON_002 で拒否する")
        void 文書作成_門が不可なら拒否() {
            CreateDocumentRequest request = new CreateDocumentRequest(
                    "新文書", "本文", null, null, null, null, null, null,
                    List.of(new RecipientEntry(50L, null)), null);
            given(scopeContentAccessGate.canAccessScopeContent(USER_ID, SCOPE_ID, SCOPE_TYPE)).willReturn(false);

            assertThatThrownBy(() -> service.createDocument(SCOPE_TYPE, SCOPE_ID, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));
            verifyNoInteractions(documentRepository, recipientRepository);
        }

        @Test
        @DisplayName("AC-0159-17: 要対応集計の未確認回覧は、門が拒否すると COMMON_002 で拒否され、文書を引かない")
        void 未確認集計_門が拒否() {
            org.mockito.Mockito.doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                    .when(scopeContentAccessGate).checkScopeContentAccess(USER_ID, SCOPE_ID, SCOPE_TYPE);

            assertThatThrownBy(() -> service.getUnconfirmedForUserInScope(SCOPE_TYPE, SCOPE_ID, USER_ID, 5))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));
            verifyNoInteractions(recipientRepository);
        }
    }

    // ========================================
    // listRecipients
    // ========================================

    @Nested
    @DisplayName("listRecipients")
    class ListRecipients {

        @Test
        @DisplayName("正常系: 受信者一覧が返却される")
        void 受信者一覧_正常() {
            CirculationRecipientEntity entity = CirculationRecipientEntity.builder()
                    .documentId(DOCUMENT_ID).userId(USER_ID).sortOrder(0).build();
            RecipientResponse response = new RecipientResponse(RECIPIENT_ID, DOCUMENT_ID, USER_ID,
                    0, "PENDING", null, null, null, null, null, null, null);
            // CMP-261206-0222: 文書不在は読めない相手と同一の不在応答になるため、文書の実在を前提に置く
            given(documentRepository.findById(DOCUMENT_ID)).willReturn(Optional.of(createDraft()));
            given(recipientRepository.findByDocumentIdOrderBySortOrderAsc(DOCUMENT_ID))
                    .willReturn(List.of(entity));
            given(circulationMapper.toRecipientResponseList(any())).willReturn(List.of(response));

            List<RecipientResponse> result = service.listRecipients(DOCUMENT_ID);

            assertThat(result).hasSize(1);
        }
    }

    // ========================================
    // addRecipients
    // ========================================

    @Nested
    @DisplayName("addRecipients")
    class AddRecipients {

        @Test
        @DisplayName("正常系: 受信者が追加される")
        void 受信者追加_正常() {
            CirculationDocumentEntity document = createDraft();
            given(documentRepository.findByIdAndScopeTypeAndScopeId(DOCUMENT_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(document));
            given(recipientRepository.existsByDocumentIdAndUserId(any(), eq(55L))).willReturn(false);
            given(recipientRepository.countByDocumentId(any())).willReturn(1L);
            given(documentRepository.save(document)).willReturn(document);
            CirculationRecipientEntity recipientEntity = CirculationRecipientEntity.builder()
                    .documentId(DOCUMENT_ID).userId(55L).sortOrder(0).build();
            given(recipientRepository.findByDocumentIdOrderBySortOrderAsc(any()))
                    .willReturn(List.of(recipientEntity));
            given(circulationMapper.toRecipientResponseList(any())).willReturn(List.of());

            AddRecipientsRequest request = new AddRecipientsRequest(
                    List.of(new RecipientEntry(55L, 0)));
            service.addRecipients(SCOPE_TYPE, SCOPE_ID, DOCUMENT_ID, request);

            verify(recipientRepository).save(any(CirculationRecipientEntity.class));
        }
    }

    // ========================================
    // removeRecipient
    // ========================================

    @Nested
    @DisplayName("removeRecipient")
    class RemoveRecipient {

        @Test
        @DisplayName("正常系: 受信者が削除される")
        void 受信者削除_正常() {
            CirculationDocumentEntity document = createDraft();
            given(documentRepository.findByIdAndScopeTypeAndScopeId(DOCUMENT_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(document));
            CirculationRecipientEntity recipient = CirculationRecipientEntity.builder()
                    .documentId(DOCUMENT_ID).userId(USER_ID).sortOrder(0).build();
            given(recipientRepository.findById(RECIPIENT_ID))
                    .willReturn(Optional.of(recipient));
            given(recipientRepository.countByDocumentId(any())).willReturn(0L);
            given(documentRepository.save(document)).willReturn(document);

            service.removeRecipient(SCOPE_TYPE, SCOPE_ID, DOCUMENT_ID, RECIPIENT_ID);

            verify(recipientRepository).delete(recipient);
        }

        @Test
        @DisplayName("異常系: 受信者不在でRECIPIENT_NOT_FOUND例外")
        void 受信者削除_不在_例外() {
            CirculationDocumentEntity document = createDraft();
            given(documentRepository.findByIdAndScopeTypeAndScopeId(DOCUMENT_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(document));
            given(recipientRepository.findById(RECIPIENT_ID))
                    .willReturn(Optional.empty());

            assertThatThrownBy(() -> service.removeRecipient(SCOPE_TYPE, SCOPE_ID, DOCUMENT_ID, RECIPIENT_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CirculationErrorCode.RECIPIENT_NOT_FOUND));
        }
    }

    // ========================================
    // listAttachments
    // ========================================

    @Nested
    @DisplayName("listAttachments")
    class ListAttachments {

        @Test
        @DisplayName("正常系: 添付ファイル一覧が返却される")
        void 添付ファイル一覧_正常() {
            CirculationAttachmentEntity entity = CirculationAttachmentEntity.builder()
                    .id(ATTACHMENT_ID)
                    .documentId(DOCUMENT_ID).fileKey("k").originalFilename("f.pdf")
                    .fileSize(100L).mimeType("application/pdf").build();
            AttachmentResponse response = new AttachmentResponse(ATTACHMENT_ID, DOCUMENT_ID,
                    "k", "f.pdf", 100L, "application/pdf", null);
            given(documentRepository.findById(DOCUMENT_ID)).willReturn(Optional.of(createDraft()));
            given(attachmentRepository.findByDocumentIdOrderByCreatedAtAsc(DOCUMENT_ID))
                    .willReturn(List.of(entity));
            given(storageAccessService.generateDownloadUrlsForList(any(), any()))
                    .willReturn(java.util.Map.of("k", "https://storage.example/k"));
            given(circulationMapper.toAttachmentResponse(entity)).willReturn(response);

            List<AttachmentResponse> result = service.listAttachments(DOCUMENT_ID);

            assertThat(result).hasSize(1);
        }
    }

    // ========================================
    // addAttachment
    // ========================================

    @Nested
    @DisplayName("addAttachment")
    class AddAttachment {

        @Test
        @DisplayName("正常系: 添付ファイルが追加される")
        void 添付ファイル追加_正常() {
            CirculationDocumentEntity document = createDraft();
            given(documentRepository.findByIdAndScopeTypeAndScopeId(DOCUMENT_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(document));
            CirculationAttachmentEntity saved = CirculationAttachmentEntity.builder()
                    .id(ATTACHMENT_ID)
                    .documentId(DOCUMENT_ID).fileKey("uploads/f.pdf").originalFilename("f.pdf")
                    .fileSize(2048L).mimeType("application/pdf").build();
            given(attachmentRepository.save(any())).willReturn(saved);
            given(documentRepository.save(document)).willReturn(document);
            AttachmentResponse response = new AttachmentResponse(ATTACHMENT_ID, DOCUMENT_ID,
                    "uploads/f.pdf", "f.pdf", 2048L, "application/pdf", null);
            given(circulationMapper.toAttachmentResponse(saved)).willReturn(response);

            CreateAttachmentRequest request = new CreateAttachmentRequest(
                    "uploads/f.pdf", "f.pdf", 2048L, "application/pdf");
            AttachmentResponse result = service.addAttachment(SCOPE_TYPE, SCOPE_ID, DOCUMENT_ID, request);

            assertThat(result.getOriginalFilename()).isEqualTo("f.pdf");
            assertThat(document.getAttachmentCount()).isEqualTo(1);
        }
    }

    // ========================================
    // removeAttachment
    // ========================================

    @Nested
    @DisplayName("removeAttachment")
    class RemoveAttachment {

        @Test
        @DisplayName("正常系: 添付ファイルが削除される")
        void 添付ファイル削除_正常() {
            CirculationDocumentEntity document = createDraft();
            document.incrementAttachmentCount();
            given(documentRepository.findByIdAndScopeTypeAndScopeId(DOCUMENT_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(document));
            CirculationAttachmentEntity attachment = CirculationAttachmentEntity.builder()
                    .documentId(DOCUMENT_ID).fileKey("k").originalFilename("f.pdf")
                    .fileSize(100L).mimeType("application/pdf").build();
            given(attachmentRepository.findByIdAndDocumentId(ATTACHMENT_ID, DOCUMENT_ID))
                    .willReturn(Optional.of(attachment));
            given(documentRepository.save(document)).willReturn(document);

            service.removeAttachment(SCOPE_TYPE, SCOPE_ID, DOCUMENT_ID, ATTACHMENT_ID, USER_ID);

            verify(attachmentRepository).delete(attachment);
            assertThat(document.getAttachmentCount()).isEqualTo(0);
        }

        @Test
        @DisplayName("異常系: 添付ファイル不在でATTACHMENT_NOT_FOUND例外")
        void 添付ファイル削除_不在_例外() {
            CirculationDocumentEntity document = createDraft();
            given(documentRepository.findByIdAndScopeTypeAndScopeId(DOCUMENT_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(document));
            given(attachmentRepository.findByIdAndDocumentId(ATTACHMENT_ID, DOCUMENT_ID))
                    .willReturn(Optional.empty());

            assertThatThrownBy(() -> service.removeAttachment(
                    SCOPE_TYPE, SCOPE_ID, DOCUMENT_ID, ATTACHMENT_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CirculationErrorCode.ATTACHMENT_NOT_FOUND));
        }
    }

    // ========================================
    // listCreatedDocuments
    // ========================================

    @Nested
    @DisplayName("listCreatedDocuments")
    class ListCreatedDocuments {

        @Test
        @DisplayName("正常系: 自分が作成した文書一覧が返却される")
        void 作成文書一覧_正常() {
            CirculationDocumentEntity entity = createDraft();
            Page<CirculationDocumentEntity> page = new PageImpl<>(List.of(entity));
            given(documentRepository.findByCreatedByOrderByCreatedAtDesc(eq(USER_ID), any()))
                    .willReturn(page);
            given(circulationMapper.toDocumentResponse(entity)).willReturn(mockDocResponse());

            Page<DocumentResponse> result = service.listCreatedDocuments(USER_ID, PageRequest.of(0, 10));

            assertThat(result.getContent()).hasSize(1);
        }
    }

    // ========================================
    // activateDocument - SEQUENTIAL mode
    // ========================================

    @Nested
    @DisplayName("activateDocument SEQUENTIAL")
    class ActivateDocumentSequential {

        @Test
        @DisplayName("正常系: SEQUENTIALモードで公開するとsequentialCountが設定される")
        void SEQUENTIAL_公開_sequentialCount設定() {
            CirculationDocumentEntity entity = CirculationDocumentEntity.builder()
                    .scopeType(SCOPE_TYPE).scopeId(SCOPE_ID).createdBy(USER_ID)
                    .title("文書").body("本文")
                    .circulationMode(CirculationMode.SEQUENTIAL)
                    .build();
            given(documentRepository.findByIdAndScopeTypeAndScopeId(DOCUMENT_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(entity));
            given(recipientRepository.countByDocumentId(DOCUMENT_ID)).willReturn(3L);
            CirculationDocumentEntity saved = CirculationDocumentEntity.builder()
                    .scopeType(SCOPE_TYPE).scopeId(SCOPE_ID).createdBy(USER_ID)
                    .title("文書").body("本文")
                    .circulationMode(CirculationMode.SEQUENTIAL)
                    .sequentialCount(3)
                    .build();
            given(documentRepository.save(any())).willReturn(saved);
            given(circulationMapper.toDocumentResponse(any())).willReturn(mockDocResponse());

            service.activateDocument(SCOPE_TYPE, SCOPE_ID, DOCUMENT_ID);

            verify(documentRepository).save(any());
        }

        @Test
        @DisplayName("AC-7: HYBRIDモードで公開してもsequentialCountはcreate時のNのまま上書きされない")
        void HYBRID_公開_sequentialCount非上書き() {
            // create 時に N=2 が入っている HYBRID 文書。activate で recipientCount(=5) に
            // 上書きされてはならない（SEQUENTIAL のみ上書き対象）。
            CirculationDocumentEntity entity = CirculationDocumentEntity.builder()
                    .scopeType(SCOPE_TYPE).scopeId(SCOPE_ID).createdBy(USER_ID)
                    .title("文書").body("本文")
                    .circulationMode(CirculationMode.HYBRID)
                    .sequentialCount(2)
                    .build();
            given(documentRepository.findByIdAndScopeTypeAndScopeId(DOCUMENT_ID, SCOPE_TYPE, SCOPE_ID))
                    .willReturn(Optional.of(entity));
            given(recipientRepository.countByDocumentId(DOCUMENT_ID)).willReturn(5L);
            given(documentRepository.save(any())).willAnswer(inv -> inv.getArgument(0));
            given(circulationMapper.toDocumentResponse(any())).willReturn(mockDocResponse());

            service.activateDocument(SCOPE_TYPE, SCOPE_ID, DOCUMENT_ID);

            assertThat(entity.getSequentialCount()).isEqualTo(2);
        }
    }
}
