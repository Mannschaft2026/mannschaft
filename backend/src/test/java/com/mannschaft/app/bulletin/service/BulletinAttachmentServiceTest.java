package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.bulletin.BulletinErrorCode;
import com.mannschaft.app.bulletin.BulletinMapper;
import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.TargetType;
import com.mannschaft.app.bulletin.dto.AttachmentDownloadUrlResponse;
import com.mannschaft.app.bulletin.dto.AttachmentPresignRequest;
import com.mannschaft.app.bulletin.dto.AttachmentPresignResponse;
import com.mannschaft.app.bulletin.dto.AttachmentResponse;
import com.mannschaft.app.bulletin.dto.CreateAttachmentRequest;
import com.mannschaft.app.bulletin.entity.BulletinAttachmentEntity;
import com.mannschaft.app.bulletin.entity.BulletinReplyEntity;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinAttachmentRepository;
import com.mannschaft.app.bulletin.repository.BulletinReplyRepository;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.DomainEventPublisher;
import com.mannschaft.app.common.storage.PresignedUploadResult;
import com.mannschaft.app.common.storage.S3ObjectDeleteEvent;
import com.mannschaft.app.common.storage.StorageService;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAccessService;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.common.storage.quota.StorageFeatureType;
import com.mannschaft.app.common.storage.quota.StorageQuotaService;
import com.mannschaft.app.common.storage.quota.StorageScopeType;
import com.mannschaft.app.village.VillageErrorCode;
import com.mannschaft.app.village.service.VillageBulletinAccessService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link BulletinAttachmentService} の単体テスト（Mockito）。
 *
 * <p>presign / 確定 / 一覧 / download-url / 削除の各認可分岐（本人・モデレーター・非メンバー 403・
 * 他スコープ）、件数上限、MIME / サイズ不正、THREAD / REPLY 両対象、ORG / TEAM / VILLAGE /
 * PERSONAL を検証する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("BulletinAttachmentService 単体テスト")
class BulletinAttachmentServiceTest {

    private static final Long USER_ID = 1L;
    private static final Long OTHER_USER_ID = 2L;
    private static final Long THREAD_ID = 100L;
    private static final Long REPLY_ID = 200L;
    private static final Long TEAM_ID = 10L;
    private static final Long ORG_ID = 20L;
    private static final Long ATTACHMENT_ID = 300L;
    private static final UUID VILLAGE_ID = UUID.fromString("00000000-0000-0000-0000-0000000000aa");

    @Mock
    private BulletinAttachmentRepository attachmentRepository;
    @Mock
    private BulletinThreadRepository threadRepository;

    @Mock
    private com.mannschaft.app.bulletin.service.BulletinSurveyDraftGate surveyDraftGate;
    @Mock
    private BulletinReplyRepository replyRepository;
    @Mock
    private BulletinMapper bulletinMapper;
    @Mock
    private BulletinAccessGuard accessGuard;
    @Mock
    private VillageBulletinAccessService villageBulletinAccessService;
    @Mock
    private StorageQuotaService storageQuotaService;
    @Mock
    private StorageService storageService;
    @Mock
    private StorageAclService storageAclService;
    @Mock
    private StorageAccessService storageAccessService;
    @Mock
    private AuditLogService auditLogService;
    @Mock
    private DomainEventPublisher domainEventPublisher;
    @Mock
    private com.mannschaft.app.tournament.service.TournamentContactAccessService tournamentContactAccessService;

    @InjectMocks
    private BulletinAttachmentService service;

    @org.junit.jupiter.api.BeforeEach
    void allowNoListAttachmentsByDefault() {
        org.mockito.Mockito.lenient().when(storageAccessService.generateDownloadUrlsForList(any(), any()))
                .thenReturn(Map.of());
    }

    // ─── ヘルパ ───

    private BulletinThreadEntity teamThread() {
        return BulletinThreadEntity.builder()
                .id(THREAD_ID)
                .scopeType(ScopeType.TEAM).scopeId(TEAM_ID).authorId(USER_ID).build();
    }

    private BulletinThreadEntity orgThread() {
        return BulletinThreadEntity.builder()
                .id(THREAD_ID)
                .scopeType(ScopeType.ORGANIZATION).scopeId(ORG_ID).authorId(USER_ID).build();
    }

    private BulletinThreadEntity villageThread() {
        return BulletinThreadEntity.builder()
                .id(THREAD_ID)
                .scopeType(ScopeType.VILLAGE).scopeId(0L)
                .scopeVillageId(VILLAGE_ID).authorId(USER_ID).build();
    }

    private BulletinThreadEntity personalThread(Long ownerId) {
        return BulletinThreadEntity.builder()
                .id(THREAD_ID)
                .scopeType(ScopeType.PERSONAL).scopeId(ownerId).authorId(ownerId).build();
    }

    private AttachmentPresignRequest presignReq(TargetType type, Long targetId) {
        return new AttachmentPresignRequest(type, targetId, "doc.pdf", "application/pdf", 1024L);
    }

    private CreateAttachmentRequest createReq(TargetType type, Long targetId) {
        return new CreateAttachmentRequest(type, targetId, "bulletin/k", "doc.pdf", 1024L, "application/pdf");
    }

    private BulletinAttachmentEntity attachment(Long createdBy) {
        return BulletinAttachmentEntity.builder()
                .id(ATTACHMENT_ID).targetType(TargetType.THREAD).targetId(THREAD_ID)
                .fileKey("bulletin/key").originalFilename("doc.pdf").fileSize(1024L)
                .contentType("application/pdf").createdBy(createdBy).build();
    }

    private BulletinAttachmentEntity dangerousAttachment() {
        return BulletinAttachmentEntity.builder().id(ATTACHMENT_ID).targetType(TargetType.THREAD).targetId(THREAD_ID)
                .fileKey("bulletin/unsafe").originalFilename("unsafe.html").fileSize(1024L)
                .contentType("text/html").createdBy(USER_ID).build();
    }

    @Test
    @DisplayName("PREVIEW-15 危険な保存 MIME は添付一覧の署名対象にも含めない")
    void 危険MIMEを一覧から除外する() {
        given(threadRepository.findById(THREAD_ID)).willReturn(Optional.of(teamThread()));
        given(attachmentRepository.findByTargetTypeAndTargetIdOrderByCreatedAtAsc(TargetType.THREAD, THREAD_ID))
                .willReturn(List.of(dangerousAttachment()));
        assertThat(service.listThreadAttachments(THREAD_ID, USER_ID)).isEmpty();
        verify(storageAccessService).generateDownloadUrlsForList(eq(List.of()), any());
        verify(accessGuard).checkScopeContentAccess(USER_ID, ScopeType.TEAM, TEAM_ID);
    }

    @Test
    @DisplayName("PREVIEW-16 危険 MIME の download は最新 ACL を確認後に拒否")
    void 危険MIMEのdownloadを拒否する() {
        given(attachmentRepository.findById(ATTACHMENT_ID)).willReturn(Optional.of(dangerousAttachment()));
        given(threadRepository.findById(THREAD_ID)).willReturn(Optional.of(teamThread()));
        given(storageAccessService.generateDownloadUrl(any(), any(), any(), any(), any())).willReturn("signed");
        assertThatThrownBy(() -> service.generateDownloadUrl(ATTACHMENT_ID, USER_ID))
                .isInstanceOf(BusinessException.class).extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(BulletinErrorCode.ATTACHMENT_INVALID_CONTENT_TYPE);
        verify(storageAccessService).generateDownloadUrl(eq("bulletin/unsafe"), any(), any(), any(), any());
    }

    @Test
    @DisplayName("PREVIEW-16 ACL 拒否は MIME 拒否より先に適用する")
    void downloadの最新ACL拒否を維持する() {
        given(attachmentRepository.findById(ATTACHMENT_ID)).willReturn(Optional.of(dangerousAttachment()));
        given(threadRepository.findById(THREAD_ID)).willReturn(Optional.of(teamThread()));
        given(storageAccessService.generateDownloadUrl(any(), any(), any(), any(), any()))
                .willThrow(new BusinessException(CommonErrorCode.COMMON_002));
        assertThatThrownBy(() -> service.generateDownloadUrl(ATTACHMENT_ID, USER_ID))
                .isInstanceOf(BusinessException.class).extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(CommonErrorCode.COMMON_002);
    }

    @Test
    @DisplayName("CMP-261116-0726 AC-7: 添付ID指定の閲覧メタ取得は、親スレッドが削除済みなら添付の不在コード（BULLETIN_007）")
    void 親スレッド欠落の閲覧メタは添付の不在コード() {
        given(attachmentRepository.findById(ATTACHMENT_ID)).willReturn(Optional.of(attachment(USER_ID)));
        given(threadRepository.findById(THREAD_ID)).willReturn(Optional.empty());
        assertThatThrownBy(() -> service.getAttachmentReadMetadata(ATTACHMENT_ID))
                .isInstanceOf(BusinessException.class).extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(BulletinErrorCode.ATTACHMENT_NOT_FOUND);
    }

    @Test
    @DisplayName("CMP-261116-0726 AC-7: 返信の親が欠落した添付の DL URL も添付の不在コード（BULLETIN_007）")
    void 返信欠落の添付DLは添付の不在コード() {
        BulletinAttachmentEntity replyAttachment = BulletinAttachmentEntity.builder()
                .id(ATTACHMENT_ID).targetType(TargetType.REPLY).targetId(77L)
                .fileKey("bulletin/key").originalFilename("doc.pdf").fileSize(1024L)
                .contentType("application/pdf").createdBy(USER_ID).build();
        given(attachmentRepository.findById(ATTACHMENT_ID)).willReturn(Optional.of(replyAttachment));
        given(replyRepository.findById(77L)).willReturn(Optional.empty());
        assertThatThrownBy(() -> service.generateDownloadUrl(ATTACHMENT_ID, USER_ID))
                .isInstanceOf(BusinessException.class).extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(BulletinErrorCode.ATTACHMENT_NOT_FOUND);
    }

    // ─────────────────────────────────────────────
    @Nested
    @DisplayName("presign（アップロード URL 発行）")
    class Presign {

        @Test
        @DisplayName("TEAM スレッドにメンバーが presign 発行できる")
        void teamThreadMember() {
            given(threadRepository.findById(THREAD_ID)).willReturn(Optional.of(teamThread()));
            given(attachmentRepository.findByTargetTypeAndTargetIdOrderByCreatedAtAsc(TargetType.THREAD, THREAD_ID))
                    .willReturn(List.of());
            given(storageService.generateUploadUrl(any(), eq("application/pdf"), any(Duration.class)))
                    .willReturn(new PresignedUploadResult("https://r2/put", "k", 900L));

            AttachmentPresignResponse res = service.generateUploadUrl(presignReq(TargetType.THREAD, THREAD_ID), USER_ID);

            assertThat(res.uploadUrl()).isEqualTo("https://r2/put");
            assertThat(res.fileKey()).startsWith("bulletin/TEAM/" + TEAM_ID + "/THREAD/" + THREAD_ID + "/");
            verify(accessGuard).checkScopeContentAccess(USER_ID, ScopeType.TEAM, TEAM_ID);
            verify(storageQuotaService).checkQuota(StorageScopeType.TEAM, TEAM_ID, 1024L);
            verify(storageAclService).registerPending(
                    org.mockito.ArgumentMatchers.startsWith("bulletin/TEAM/"), eq(USER_ID),
                    eq(StorageAclScope.team(TEAM_ID)), eq("application/pdf"), any(Duration.class),
                    eq(new StorageAclContentReference("BULLETIN_THREAD", THREAD_ID.toString())));
        }

        @Test
        @DisplayName("REPLY 対象は返信→スレッドを逆引きして認可する")
        void replyTargetReverseLookup() {
            BulletinReplyEntity reply = BulletinReplyEntity.builder()
                    .threadId(THREAD_ID).authorId(USER_ID).build();
            given(replyRepository.findById(REPLY_ID)).willReturn(Optional.of(reply));
            given(threadRepository.findById(THREAD_ID)).willReturn(Optional.of(teamThread()));
            given(attachmentRepository.findByTargetTypeAndTargetIdOrderByCreatedAtAsc(TargetType.REPLY, REPLY_ID))
                    .willReturn(List.of());
            given(storageService.generateUploadUrl(any(), any(), any(Duration.class)))
                    .willReturn(new PresignedUploadResult("https://r2/put", "k", 900L));

            AttachmentPresignResponse res = service.generateUploadUrl(presignReq(TargetType.REPLY, REPLY_ID), USER_ID);

            assertThat(res.fileKey()).contains("/REPLY/" + REPLY_ID + "/");
            verify(accessGuard).checkScopeContentAccess(USER_ID, ScopeType.TEAM, TEAM_ID);
        }

        @Test
        @DisplayName("非メンバーは 403（COMMON_002）— presign 不可")
        void nonMemberForbidden() {
            given(threadRepository.findById(THREAD_ID)).willReturn(Optional.of(teamThread()));
            doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                    .when(accessGuard).checkScopeContentAccess(OTHER_USER_ID, ScopeType.TEAM, TEAM_ID);

            assertThatThrownBy(() -> service.generateUploadUrl(presignReq(TargetType.THREAD, THREAD_ID), OTHER_USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(CommonErrorCode.COMMON_002);
            verify(storageService, never()).generateUploadUrl(any(), any(), any());
        }

        @Test
        @DisplayName("VILLAGE は村閲覧認可（MEMBERS_ONLY 非メンバーは VILLAGE_BULLETIN_VIEW_FORBIDDEN）")
        void villageNonMemberForbidden() {
            given(threadRepository.findById(THREAD_ID)).willReturn(Optional.of(villageThread()));
            doThrow(new BusinessException(VillageErrorCode.VILLAGE_BULLETIN_VIEW_FORBIDDEN))
                    .when(villageBulletinAccessService).checkVillageBulletinViewAccess(VILLAGE_ID, OTHER_USER_ID);

            assertThatThrownBy(() -> service.generateUploadUrl(presignReq(TargetType.THREAD, THREAD_ID), OTHER_USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(VillageErrorCode.VILLAGE_BULLETIN_VIEW_FORBIDDEN);
        }

        @Test
        @DisplayName("VILLAGE のクォータは操作者の PERSONAL スコープに計上され、fileKey に村UUIDを含む")
        void villageQuotaFallsBackToPersonal() {
            given(threadRepository.findById(THREAD_ID)).willReturn(Optional.of(villageThread()));
            given(attachmentRepository.findByTargetTypeAndTargetIdOrderByCreatedAtAsc(TargetType.THREAD, THREAD_ID))
                    .willReturn(List.of());
            given(storageService.generateUploadUrl(any(), any(), any(Duration.class)))
                    .willReturn(new PresignedUploadResult("https://r2/put", "k", 900L));

            AttachmentPresignResponse res = service.generateUploadUrl(presignReq(TargetType.THREAD, THREAD_ID), USER_ID);

            assertThat(res.fileKey()).startsWith("bulletin/VILLAGE/" + VILLAGE_ID + "/");
            verify(storageQuotaService).checkQuota(StorageScopeType.PERSONAL, USER_ID, 1024L);
        }

        @Test
        @DisplayName("MIME ホワイトリスト外は ATTACHMENT_INVALID_CONTENT_TYPE")
        void invalidMime() {
            given(threadRepository.findById(THREAD_ID)).willReturn(Optional.of(teamThread()));
            AttachmentPresignRequest req =
                    new AttachmentPresignRequest(TargetType.THREAD, THREAD_ID, "x.svg", "image/svg+xml", 100L);

            assertThatThrownBy(() -> service.generateUploadUrl(req, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(BulletinErrorCode.ATTACHMENT_INVALID_CONTENT_TYPE);
        }

        @Test
        @DisplayName("サイズ上限超過は ATTACHMENT_SIZE_EXCEEDED")
        void sizeExceeded() {
            given(threadRepository.findById(THREAD_ID)).willReturn(Optional.of(teamThread()));
            AttachmentPresignRequest req = new AttachmentPresignRequest(
                    TargetType.THREAD, THREAD_ID, "big.pdf", "application/pdf",
                    BulletinAttachmentService.MAX_FILE_SIZE_BYTES + 1);

            assertThatThrownBy(() -> service.generateUploadUrl(req, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(BulletinErrorCode.ATTACHMENT_SIZE_EXCEEDED);
        }

        @Test
        @DisplayName("件数上限（5）到達は ATTACHMENT_LIMIT_EXCEEDED")
        void countExceeded() {
            given(threadRepository.findById(THREAD_ID)).willReturn(Optional.of(teamThread()));
            given(attachmentRepository.findByTargetTypeAndTargetIdOrderByCreatedAtAsc(TargetType.THREAD, THREAD_ID))
                    .willReturn(List.of(attachment(USER_ID), attachment(USER_ID), attachment(USER_ID),
                            attachment(USER_ID), attachment(USER_ID)));

            assertThatThrownBy(() -> service.generateUploadUrl(presignReq(TargetType.THREAD, THREAD_ID), USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(BulletinErrorCode.ATTACHMENT_LIMIT_EXCEEDED);
        }

        @Test
        @DisplayName("対象スレッドが存在しない場合は ATTACHMENT_TARGET_NOT_FOUND")
        void targetNotFound() {
            given(threadRepository.findById(THREAD_ID)).willReturn(Optional.empty());

            assertThatThrownBy(() -> service.generateUploadUrl(presignReq(TargetType.THREAD, THREAD_ID), USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(BulletinErrorCode.ATTACHMENT_TARGET_NOT_FOUND);
        }
    }

    // ─────────────────────────────────────────────
    @Nested
    @DisplayName("確定（メタデータ登録）")
    class Confirm {

        @Test
        @DisplayName("ORG スレッドにメンバーが確定でき、recordUpload が発火する")
        void orgConfirm() {
            given(threadRepository.findById(THREAD_ID)).willReturn(Optional.of(orgThread()));
            given(attachmentRepository.findByTargetTypeAndTargetIdOrderByCreatedAtAsc(TargetType.THREAD, THREAD_ID))
                    .willReturn(List.of());
            BulletinAttachmentEntity saved = attachment(USER_ID);
            given(attachmentRepository.save(any())).willReturn(saved);
            given(bulletinMapper.toAttachmentResponse(saved)).willReturn(
                    new AttachmentResponse(ATTACHMENT_ID, "THREAD", THREAD_ID, "bulletin/key",
                            "doc.pdf", 1024L, "application/pdf", USER_ID, null));

            AttachmentResponse res = service.confirmAttachment(createReq(TargetType.THREAD, THREAD_ID), USER_ID);

            assertThat(res.getId()).isEqualTo(ATTACHMENT_ID);
            verify(accessGuard).checkScopeContentAccess(USER_ID, ScopeType.ORGANIZATION, ORG_ID);
            verify(storageQuotaService).recordUpload(
                    eq(StorageScopeType.ORGANIZATION), eq(ORG_ID), eq(1024L),
                    eq(StorageFeatureType.BULLETIN), any(), eq(ATTACHMENT_ID), eq(USER_ID));
            verify(storageAclService).claimPending(
                    eq("bulletin/k"), eq(USER_ID), eq(StorageAclScope.organization(ORG_ID)),
                    eq(new StorageAclContentReference("BULLETIN_THREAD", THREAD_ID.toString())),
                    eq(new StorageAclAttachmentBinding("BULLETIN_ATTACHMENT", ATTACHMENT_ID.toString())));
        }

        @Test
        @DisplayName("非メンバーの確定は 403 で save されない")
        void confirmNonMemberForbidden() {
            given(threadRepository.findById(THREAD_ID)).willReturn(Optional.of(teamThread()));
            doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                    .when(accessGuard).checkScopeContentAccess(OTHER_USER_ID, ScopeType.TEAM, TEAM_ID);

            assertThatThrownBy(() -> service.confirmAttachment(createReq(TargetType.THREAD, THREAD_ID), OTHER_USER_ID))
                    .isInstanceOf(BusinessException.class);
            verify(attachmentRepository, never()).save(any());
        }
    }

    // ─────────────────────────────────────────────
    @Nested
    @DisplayName("一覧取得")
    class ListAttachments {

        @Test
        @DisplayName("スレッド一覧は閲覧認可後に取得する")
        void listThread() {
            given(threadRepository.findById(THREAD_ID)).willReturn(Optional.of(teamThread()));
            given(attachmentRepository.findByTargetTypeAndTargetIdOrderByCreatedAtAsc(TargetType.THREAD, THREAD_ID))
                    .willReturn(List.of(attachment(USER_ID)));
            given(storageAccessService.generateDownloadUrlsForList(any(), any())).willReturn(Map.of(
                    "bulletin/key", "https://r2/get?sig=x"));
            given(bulletinMapper.toAttachmentResponse(any())).willReturn(
                    new AttachmentResponse(ATTACHMENT_ID, "THREAD", THREAD_ID, "k", "doc.pdf", 1024L,
                            "application/pdf", USER_ID, null));

            List<AttachmentResponse> res = service.listThreadAttachments(THREAD_ID, USER_ID);

            assertThat(res).hasSize(1);
            verify(accessGuard).checkScopeContentAccess(USER_ID, ScopeType.TEAM, TEAM_ID);
        }

        @Test
        @DisplayName("返信一覧は返信→スレッド逆引きで閲覧認可する")
        void listReply() {
            BulletinReplyEntity reply = BulletinReplyEntity.builder()
                    .threadId(THREAD_ID).authorId(USER_ID).build();
            given(replyRepository.findById(REPLY_ID)).willReturn(Optional.of(reply));
            given(threadRepository.findById(THREAD_ID)).willReturn(Optional.of(orgThread()));
            given(attachmentRepository.findByTargetTypeAndTargetIdOrderByCreatedAtAsc(TargetType.REPLY, REPLY_ID))
                    .willReturn(List.of());
            service.listReplyAttachments(REPLY_ID, USER_ID);

            verify(accessGuard).checkScopeContentAccess(USER_ID, ScopeType.ORGANIZATION, ORG_ID);
        }
    }

    // ─────────────────────────────────────────────
    @Nested
    @DisplayName("download-url 発行")
    class DownloadUrl {

        @Test
        @DisplayName("閲覧認可後に短命 GET URL を返し、生 fileKey は返さない")
        void downloadUrlSuccess() {
            given(attachmentRepository.findById(ATTACHMENT_ID)).willReturn(Optional.of(attachment(USER_ID)));
            given(threadRepository.findById(THREAD_ID)).willReturn(Optional.of(teamThread()));
            given(storageAccessService.generateDownloadUrl(eq("bulletin/key"), any(), any(), any(), any(Duration.class)))
                    .willReturn("https://r2/get?sig=x");

            AttachmentDownloadUrlResponse res = service.generateDownloadUrl(ATTACHMENT_ID, USER_ID);

            assertThat(res.downloadUrl()).isEqualTo("https://r2/get?sig=x");
            assertThat(res.expiresInSeconds()).isPositive();
            verify(accessGuard).checkScopeContentAccess(USER_ID, ScopeType.TEAM, TEAM_ID);
        }

        @Test
        @DisplayName("存在しない添付は ATTACHMENT_NOT_FOUND")
        void notFound() {
            given(attachmentRepository.findById(ATTACHMENT_ID)).willReturn(Optional.empty());

            assertThatThrownBy(() -> service.generateDownloadUrl(ATTACHMENT_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(BulletinErrorCode.ATTACHMENT_NOT_FOUND);
        }

        @Test
        @DisplayName("非メンバーの download-url は 403")
        void downloadForbidden() {
            given(attachmentRepository.findById(ATTACHMENT_ID)).willReturn(Optional.of(attachment(USER_ID)));
            given(threadRepository.findById(THREAD_ID)).willReturn(Optional.of(teamThread()));
            doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                    .when(accessGuard).checkScopeContentAccess(OTHER_USER_ID, ScopeType.TEAM, TEAM_ID);

            assertThatThrownBy(() -> service.generateDownloadUrl(ATTACHMENT_ID, OTHER_USER_ID))
                    .isInstanceOf(BusinessException.class);
            verify(storageService, never()).generateDownloadUrl(any(), any());
        }
    }

    // ─────────────────────────────────────────────
    @Nested
    @DisplayName("削除")
    class Delete {

        @Test
        @DisplayName("本人は削除でき、R2 削除・recordDeletion・監査ログが発火する")
        void deleteByOwner() {
            given(attachmentRepository.findById(ATTACHMENT_ID)).willReturn(Optional.of(attachment(USER_ID)));
            // CMP-261216-0925: 本人の削除は論理削除済みを含めて親を引く
            given(threadRepository.findByIdIncludingDeleted(THREAD_ID)).willReturn(Optional.of(teamThread()));

            service.deleteAttachment(ATTACHMENT_ID, USER_ID);

            verify(attachmentRepository).delete(any());
            org.mockito.ArgumentCaptor<S3ObjectDeleteEvent> deleteEventCaptor =
                    org.mockito.ArgumentCaptor.forClass(S3ObjectDeleteEvent.class);
            verify(domainEventPublisher).publish(deleteEventCaptor.capture());
            assertThat(deleteEventCaptor.getValue().s3Keys()).containsExactly("bulletin/key");
            verify(storageQuotaService).recordDeletion(
                    eq(StorageScopeType.TEAM), eq(TEAM_ID), eq(1024L),
                    eq(StorageFeatureType.BULLETIN), any(), eq(ATTACHMENT_ID), eq(USER_ID));
            verify(auditLogService).record(any(), eq(USER_ID), any(), any(), any(), any(), any(), any(), any());
        }

        @Test
        @DisplayName("TEAM の他者添付は ADMIN か MANAGE_CONTENT の DEPUTY のみ削除可（非管理者は 403）")
        void teamDeleteNonOwnerNonAdminForbidden() {
            given(attachmentRepository.findById(ATTACHMENT_ID)).willReturn(Optional.of(attachment(USER_ID)));
            given(threadRepository.findById(THREAD_ID)).willReturn(Optional.of(teamThread()));
            // CMP-261216-0925: 他人の添付はスレッド削除と同じ MANAGE_CONTENT の判定（旧 checkOwnerOrAdmin は廃止）
            doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                    .when(accessGuard).requireAdminOrContentDeputy(OTHER_USER_ID, ScopeType.TEAM, TEAM_ID);

            assertThatThrownBy(() -> service.deleteAttachment(ATTACHMENT_ID, OTHER_USER_ID))
                    .isInstanceOf(BusinessException.class);
            verify(attachmentRepository, never()).delete(any());
        }

        @Test
        @DisplayName("VILLAGE の他者添付は村モデレーターのみ削除可（非モデレーターは 403）")
        void villageDeleteNonModeratorForbidden() {
            BulletinAttachmentEntity att = BulletinAttachmentEntity.builder()
                    .id(ATTACHMENT_ID).targetType(TargetType.THREAD).targetId(THREAD_ID)
                    .fileKey("k").fileSize(1024L).createdBy(USER_ID).build();
            given(attachmentRepository.findById(ATTACHMENT_ID)).willReturn(Optional.of(att));
            given(threadRepository.findById(THREAD_ID)).willReturn(Optional.of(villageThread()));
            doThrow(new BusinessException(VillageErrorCode.VILLAGE_BULLETIN_MODERATE_FORBIDDEN))
                    .when(villageBulletinAccessService).checkVillageBulletinModerator(VILLAGE_ID, OTHER_USER_ID);

            assertThatThrownBy(() -> service.deleteAttachment(ATTACHMENT_ID, OTHER_USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(VillageErrorCode.VILLAGE_BULLETIN_MODERATE_FORBIDDEN);
            verify(attachmentRepository, never()).delete(any());
        }

        @Test
        @DisplayName("VILLAGE の他者添付を村モデレーターが削除できる")
        void villageDeleteByModerator() {
            BulletinAttachmentEntity att = BulletinAttachmentEntity.builder()
                    .id(ATTACHMENT_ID).targetType(TargetType.THREAD).targetId(THREAD_ID)
                    .fileKey("k").fileSize(1024L).createdBy(USER_ID).build();
            given(attachmentRepository.findById(ATTACHMENT_ID)).willReturn(Optional.of(att));
            given(threadRepository.findById(THREAD_ID)).willReturn(Optional.of(villageThread()));

            service.deleteAttachment(ATTACHMENT_ID, OTHER_USER_ID);

            verify(villageBulletinAccessService).checkVillageBulletinModerator(VILLAGE_ID, OTHER_USER_ID);
            verify(attachmentRepository).delete(att);
            // VILLAGE は作成者の PERSONAL スコープへ減算（upload と対称）
            verify(storageQuotaService).recordDeletion(
                    eq(StorageScopeType.PERSONAL), eq(USER_ID), eq(1024L),
                    eq(StorageFeatureType.BULLETIN), any(), eq(ATTACHMENT_ID), eq(OTHER_USER_ID));
        }

        @Test
        // CMP-261216-0925: 所有者でなければ掲示板が見えないため、403 ではなく添付の不在と同じ 404
        @DisplayName("PERSONAL は本人以外は削除不可（不在と同じ 404）")
        void personalDeleteNonOwnerForbidden() {
            BulletinAttachmentEntity att = BulletinAttachmentEntity.builder()
                    .id(ATTACHMENT_ID).targetType(TargetType.THREAD).targetId(THREAD_ID)
                    .fileKey("k").fileSize(1024L).createdBy(USER_ID).build();
            given(attachmentRepository.findById(ATTACHMENT_ID)).willReturn(Optional.of(att));
            given(threadRepository.findById(THREAD_ID)).willReturn(Optional.of(personalThread(USER_ID)));

            assertThatThrownBy(() -> service.deleteAttachment(ATTACHMENT_ID, OTHER_USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(BulletinErrorCode.ATTACHMENT_NOT_FOUND);
            verify(attachmentRepository, never()).delete(any());
        }

        @Test
        @DisplayName("R2削除は同期呼出しせず削除イベントへ委譲する")
        void deleteDelegatesR2DeletionToEvent() {
            given(attachmentRepository.findById(ATTACHMENT_ID)).willReturn(Optional.of(attachment(USER_ID)));
            // CMP-261216-0925: 本人の削除は論理削除済みを含めて親を引く
            given(threadRepository.findByIdIncludingDeleted(THREAD_ID)).willReturn(Optional.of(teamThread()));
            service.deleteAttachment(ATTACHMENT_ID, USER_ID);

            verify(attachmentRepository).delete(any());
            verify(auditLogService).record(any(), eq(USER_ID), any(), any(), any(), any(), any(), any(), any());
        }
    }

    // ─────────────────────────────────────────────
    // F08.7.1 大会/ディビジョン連絡スコープ（B2）
    // ─────────────────────────────────────────────
    @Nested
    @DisplayName("F08.7.1 大会連絡スコープ認可配線")
    class TournamentScope {

        private static final Long T_SCOPE_ID = 500L;

        private BulletinThreadEntity tournamentThread() {
            return BulletinThreadEntity.builder()
                    .id(THREAD_ID)
                    .scopeType(ScopeType.TOURNAMENT).scopeId(T_SCOPE_ID).authorId(USER_ID).build();
        }

        @Test
        @DisplayName("一覧取得: TOURNAMENT は tx 内で閲覧判定を撃たず（Facade で認可済み）checkMembership にも落ちない")
        void listAttachments大会はtx内で閲覧判定しない() {
            given(threadRepository.findById(THREAD_ID)).willReturn(Optional.of(tournamentThread()));
            given(attachmentRepository.findByTargetTypeAndTargetIdOrderByCreatedAtAsc(TargetType.THREAD, THREAD_ID))
                    .willReturn(List.of());
            service.listThreadAttachments(THREAD_ID, USER_ID);

            verify(tournamentContactAccessService, never()).checkView(any(), any(), any(), any());
            verify(accessGuard, never()).checkScopeContentAccess(any(), any(), any());
            verify(accessGuard, never()).checkMembershipForWrite(any(), any(), any());
        }

        @Test
        @DisplayName("presign: TOURNAMENT は canPost を要求し checkMembership に落ちない")
        void presign大会はcanPost() {
            given(threadRepository.findById(THREAD_ID)).willReturn(Optional.of(tournamentThread()));
            given(attachmentRepository.findByTargetTypeAndTargetIdOrderByCreatedAtAsc(TargetType.THREAD, THREAD_ID))
                    .willReturn(List.of());
            given(storageService.generateUploadUrl(any(), any(), any(Duration.class)))
                    .willReturn(new PresignedUploadResult("https://r2/put", "k", 900L));

            service.generateUploadUrl(presignReq(TargetType.THREAD, THREAD_ID), USER_ID);

            verify(tournamentContactAccessService).checkPost(
                    eq(com.mannschaft.app.tournament.ContactSpaceScopeType.TOURNAMENT), eq(T_SCOPE_ID), eq(USER_ID));
            verify(accessGuard, never()).checkScopeContentAccess(any(), any(), any());
            verify(accessGuard, never()).checkMembershipForWrite(any(), any(), any());
        }

        @Test
        @DisplayName("presign: canPost 無し（例外）は presign できない（権限昇格防止）")
        void presign非投稿権限者は不可() {
            given(threadRepository.findById(THREAD_ID)).willReturn(Optional.of(tournamentThread()));
            doThrow(new BusinessException(
                    com.mannschaft.app.tournament.TournamentErrorCode.CONTACT_SPACE_POST_FORBIDDEN))
                    .when(tournamentContactAccessService).checkPost(any(), any(), any());

            assertThatThrownBy(() -> service.generateUploadUrl(presignReq(TargetType.THREAD, THREAD_ID), OTHER_USER_ID))
                    .isInstanceOf(BusinessException.class);
            verify(accessGuard, never()).checkScopeContentAccess(any(), any(), any());
            verify(accessGuard, never()).checkMembershipForWrite(any(), any(), any());
        }

        @Test
        @DisplayName("他者添付削除: TOURNAMENT は canPost を要求し checkMembership/checkOwnerOrAdmin に落ちない")
        void delete他者はcanPost() {
            given(attachmentRepository.findById(ATTACHMENT_ID))
                    .willReturn(Optional.of(attachment(OTHER_USER_ID)));
            given(threadRepository.findById(THREAD_ID)).willReturn(Optional.of(tournamentThread()));

            service.deleteAttachment(ATTACHMENT_ID, USER_ID);

            verify(tournamentContactAccessService).checkPost(
                    eq(com.mannschaft.app.tournament.ContactSpaceScopeType.TOURNAMENT), eq(T_SCOPE_ID), eq(USER_ID));
            verify(accessGuard, never()).checkOwnerOrAdmin(any(), any(), any(), any());
        }
    }
}
