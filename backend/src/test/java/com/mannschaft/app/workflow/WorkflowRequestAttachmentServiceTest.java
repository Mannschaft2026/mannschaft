package com.mannschaft.app.workflow;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.DomainEventPublisher;
import com.mannschaft.app.common.storage.PresignedUploadResult;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.S3ObjectDeleteEvent;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclDownloadRequest;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAccessService;
import com.mannschaft.app.workflow.dto.WorkflowAttachmentPresignRequest;
import com.mannschaft.app.workflow.dto.WorkflowAttachmentPresignResponse;
import com.mannschaft.app.workflow.dto.WorkflowAttachmentRegisterRequest;
import com.mannschaft.app.workflow.dto.WorkflowAttachmentResponse;
import com.mannschaft.app.workflow.entity.WorkflowRequestAttachmentEntity;
import com.mannschaft.app.workflow.entity.WorkflowRequestEntity;
import com.mannschaft.app.workflow.repository.WorkflowRequestAttachmentRepository;
import com.mannschaft.app.workflow.repository.WorkflowRequestRepository;
import com.mannschaft.app.workflow.service.WorkflowRequestAttachmentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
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
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link WorkflowRequestAttachmentService} の単体テスト。
 *
 * <p>F05.6 Phase 11 第二陣 2-γ で追加した Pre-signed URL 発行・添付登録・添付削除の挙動を検証する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("WorkflowRequestAttachmentService 単体テスト")
class WorkflowRequestAttachmentServiceTest {

    @Mock
    private WorkflowRequestAttachmentRepository attachmentRepository;

    @Mock
    private WorkflowRequestRepository requestRepository;

    @Mock
    private WorkflowMapper workflowMapper;

    @Mock
    private R2StorageService r2StorageService;

    @Mock
    private StorageAclService storageAclService;

    @Mock
    private StorageAccessService storageAccessService;

    @Mock
    private DomainEventPublisher eventPublisher;

    /** 親チーム上限の門（CMP-261124-0159 PR-W8）。未スタブは上限内（申請者本人は従来どおり参照できる）。 */
    @Mock
    private ScopeContentAccessGate scopeContentAccessGate;

    @InjectMocks
    private WorkflowRequestAttachmentService attachmentService;

    private static final Long REQUEST_ID = 200L;
    private static final Long ATTACHMENT_ID = 500L;
    private static final Long USER_ID = 10L;

    private WorkflowRequestEntity requestEntity;

    @BeforeEach
    void setUp() {
        requestEntity = WorkflowRequestEntity.builder()
                .templateId(1L).scopeType("TEAM").scopeId(1L).title("テスト申請")
                .requestedBy(USER_ID).build();
        ReflectionTestUtils.setField(requestEntity, "id", REQUEST_ID);
    }

    @Nested
    @DisplayName("listAttachments")
    class ListAttachments {

        @Test
        @DisplayName("DB entity由来のACL tupleに一致する添付だけ返す")
        void ACL不一致を一覧から省略する() {
            WorkflowRequestAttachmentEntity allowed = WorkflowRequestAttachmentEntity.builder()
                    .requestId(REQUEST_ID).fileKey("workflow/allowed")
                    .originalFilename("allowed.pdf").fileSize(10L).uploadedBy(USER_ID).build();
            WorkflowRequestAttachmentEntity denied = WorkflowRequestAttachmentEntity.builder()
                    .requestId(REQUEST_ID).fileKey("workflow/denied")
                    .originalFilename("denied.pdf").fileSize(20L).uploadedBy(USER_ID).build();
            ReflectionTestUtils.setField(allowed, "id", 501L);
            ReflectionTestUtils.setField(denied, "id", 502L);
            WorkflowAttachmentResponse response = new WorkflowAttachmentResponse(
                    501L, REQUEST_ID, allowed.getFileKey(), "allowed.pdf", 10L, USER_ID, null);
            given(requestRepository.findById(REQUEST_ID)).willReturn(Optional.of(requestEntity));
            given(attachmentRepository.findByRequestIdOrderByCreatedAtAsc(REQUEST_ID))
                    .willReturn(List.of(allowed, denied));
            given(storageAccessService.generateDownloadUrlsForList(any(), any()))
                    .willReturn(Map.of(allowed.getFileKey(), "https://dl"));
            given(workflowMapper.toAttachmentResponseList(List.of(allowed))).willReturn(List.of(response));

            assertThat(attachmentService.listAttachments(REQUEST_ID, USER_ID))
                    .containsExactly(response);
            verify(storageAccessService).generateDownloadUrlsForList(eq(List.of(
                    new StorageAclDownloadRequest(
                            allowed.getFileKey(), StorageAclScope.team(1L),
                            new StorageAclContentReference("WORKFLOW_REQUEST", REQUEST_ID.toString()),
                            new StorageAclAttachmentBinding("WORKFLOW_REQUEST_ATTACHMENT", "501")),
                    new StorageAclDownloadRequest(
                            denied.getFileKey(), StorageAclScope.team(1L),
                            new StorageAclContentReference("WORKFLOW_REQUEST", REQUEST_ID.toString()),
                            new StorageAclAttachmentBinding("WORKFLOW_REQUEST_ATTACHMENT", "502")))),
                    any(Duration.class));
        }
    }

    @Nested
    @DisplayName("presignUpload")
    class PresignUpload {

        @Test
        @DisplayName("Pre-signed URL 発行_正常_uploadUrl と fileKey が返る")
        void Pre_signed_URL発行_正常_uploadUrlとfileKeyが返る() {
            // Given
            WorkflowAttachmentPresignRequest req = new WorkflowAttachmentPresignRequest(
                    "application/pdf", 1024L);
            given(requestRepository.findById(REQUEST_ID)).willReturn(Optional.of(requestEntity));
            given(r2StorageService.generateUploadUrl(anyString(), eq("application/pdf"), any(Duration.class)))
                    .willAnswer(invocation -> new PresignedUploadResult(
                            "https://r2.example.com/upload?sig=xyz",
                            invocation.getArgument(0),
                            900L));

            // When
            WorkflowAttachmentPresignResponse result =
                    attachmentService.presignUpload(REQUEST_ID, USER_ID, req);

            // Then
            assertThat(result.uploadUrl()).isEqualTo("https://r2.example.com/upload?sig=xyz");
            assertThat(result.fileKey()).startsWith("workflow-attachments/" + REQUEST_ID + "/");
            assertThat(result.fileKey()).endsWith(".pdf");
            assertThat(result.expiresInSeconds()).isEqualTo(900L);
            verify(storageAclService).registerPending(eq(result.fileKey()), eq(USER_ID),
                    eq(StorageAclScope.team(1L)), eq("application/pdf"), any(Duration.class),
                    eq(new StorageAclContentReference("WORKFLOW_REQUEST", REQUEST_ID.toString())));
        }

        @Test
        @DisplayName("Pre-signed URL 発行_申請が存在しない_BusinessException")
        void Pre_signed_URL発行_申請が存在しない_BusinessException() {
            // Given
            WorkflowAttachmentPresignRequest req = new WorkflowAttachmentPresignRequest(
                    "application/pdf", 1024L);
            given(requestRepository.findById(REQUEST_ID)).willReturn(Optional.empty());

            // When & Then
            assertThatThrownBy(() -> attachmentService.presignUpload(REQUEST_ID, USER_ID, req))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(WorkflowErrorCode.REQUEST_NOT_FOUND));
        }

        @Test
        @DisplayName("Pre-signed URL 発行_許可外contentType_BusinessException")
        void Pre_signed_URL発行_許可外contentType_BusinessException() {
            // Given
            WorkflowAttachmentPresignRequest req = new WorkflowAttachmentPresignRequest(
                    "application/x-msdownload", 1024L);
            given(requestRepository.findById(REQUEST_ID)).willReturn(Optional.of(requestEntity));

            // When & Then
            assertThatThrownBy(() -> attachmentService.presignUpload(REQUEST_ID, USER_ID, req))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(WorkflowErrorCode.INVALID_FIELD_VALUE));
            verify(r2StorageService, never()).generateUploadUrl(anyString(), anyString(), any());
        }
    }

    @Nested
    @DisplayName("registerAttachment")
    class RegisterAttachment {

        @Test
        @DisplayName("添付登録_正常_レスポンス返却")
        void 添付登録_正常_レスポンス返却() {
            // Given
            String fileKey = "workflow-attachments/" + REQUEST_ID + "/abc.pdf";
            WorkflowAttachmentRegisterRequest req = new WorkflowAttachmentRegisterRequest(
                    fileKey, "領収書.pdf", 2048L);
            WorkflowRequestAttachmentEntity saved = WorkflowRequestAttachmentEntity.builder()
                    .requestId(REQUEST_ID).fileKey(fileKey).originalFilename("領収書.pdf")
                    .fileSize(2048L).uploadedBy(USER_ID).build();
            ReflectionTestUtils.setField(saved, "id", ATTACHMENT_ID);
            WorkflowAttachmentResponse response = new WorkflowAttachmentResponse(
                    ATTACHMENT_ID, REQUEST_ID, fileKey, "領収書.pdf", 2048L, USER_ID, null);

            given(requestRepository.findById(REQUEST_ID)).willReturn(Optional.of(requestEntity));
            given(attachmentRepository.save(any(WorkflowRequestAttachmentEntity.class))).willReturn(saved);
            given(workflowMapper.toAttachmentResponse(saved)).willReturn(response);

            // When
            WorkflowAttachmentResponse result =
                    attachmentService.registerAttachment(REQUEST_ID, USER_ID, req);

            // Then
            assertThat(result.getFileKey()).isEqualTo(fileKey);
            assertThat(result.getOriginalFilename()).isEqualTo("領収書.pdf");
            verify(storageAclService).claimPending(eq(fileKey), eq(USER_ID), eq(StorageAclScope.team(1L)),
                    eq(new StorageAclContentReference("WORKFLOW_REQUEST", REQUEST_ID.toString())),
                    eq(new StorageAclAttachmentBinding("WORKFLOW_REQUEST_ATTACHMENT", ATTACHMENT_ID.toString())));
        }

        @Test
        @DisplayName("添付登録_fileKey prefix 不一致_BusinessException")
        void 添付登録_fileKey_prefix不一致_BusinessException() {
            // Given
            WorkflowAttachmentRegisterRequest req = new WorkflowAttachmentRegisterRequest(
                    "workflow-attachments/999/abc.pdf", "領収書.pdf", 2048L);
            given(requestRepository.findById(REQUEST_ID)).willReturn(Optional.of(requestEntity));

            // When & Then
            assertThatThrownBy(() -> attachmentService.registerAttachment(REQUEST_ID, USER_ID, req))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(WorkflowErrorCode.INVALID_FIELD_VALUE));
            verify(attachmentRepository, never()).save(any());
        }
    }

    @Nested
    @DisplayName("deleteAttachment")
    class DeleteAttachment {

        @Test
        @DisplayName("添付削除_正常_ACLとDBを削除し物理削除をcommit後イベントへ委譲する")
        void 添付削除_正常_物理削除イベントを発行する() {
            // Given
            WorkflowRequestAttachmentEntity entity = WorkflowRequestAttachmentEntity.builder()
                    .requestId(REQUEST_ID)
                    .fileKey("workflow-attachments/" + REQUEST_ID + "/abc.pdf")
                    .originalFilename("a.pdf").fileSize(1L).build();
            ReflectionTestUtils.setField(entity, "id", ATTACHMENT_ID);
            given(requestRepository.findById(REQUEST_ID)).willReturn(Optional.of(requestEntity));
            given(attachmentRepository.findByIdAndRequestId(ATTACHMENT_ID, REQUEST_ID))
                    .willReturn(Optional.of(entity));

            // When
            attachmentService.deleteAttachment(REQUEST_ID, ATTACHMENT_ID, USER_ID);

            // Then
            verify(storageAclService).releaseClaimed(entity.getFileKey(),
                    new StorageAclAttachmentBinding("WORKFLOW_REQUEST_ATTACHMENT", ATTACHMENT_ID.toString()));
            verify(attachmentRepository).delete(entity);
            verify(eventPublisher).publish(argThat(event ->
                    event instanceof S3ObjectDeleteEvent deleteEvent
                            && deleteEvent.s3Keys().equals(List.of(entity.getFileKey()))));
            verify(r2StorageService, never()).delete(anyString());
        }

        @Test
        @DisplayName("添付削除_存在しない_BusinessException")
        void 添付削除_存在しない_BusinessException() {
            // Given
            given(requestRepository.findById(REQUEST_ID)).willReturn(Optional.of(requestEntity));
            given(attachmentRepository.findByIdAndRequestId(ATTACHMENT_ID, REQUEST_ID))
                    .willReturn(Optional.empty());

            // When & Then
            assertThatThrownBy(() -> attachmentService.deleteAttachment(REQUEST_ID, ATTACHMENT_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(WorkflowErrorCode.ATTACHMENT_NOT_FOUND));
        }
    }
}
