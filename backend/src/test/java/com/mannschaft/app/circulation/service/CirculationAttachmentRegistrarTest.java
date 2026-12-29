package com.mannschaft.app.circulation.service;

import com.mannschaft.app.circulation.CirculationErrorCode;
import com.mannschaft.app.circulation.CirculationMapper;
import com.mannschaft.app.circulation.dto.AttachmentResponse;
import com.mannschaft.app.circulation.dto.CreateAttachmentRequest;
import com.mannschaft.app.circulation.entity.CirculationAttachmentEntity;
import com.mannschaft.app.circulation.entity.CirculationDocumentEntity;
import com.mannschaft.app.circulation.repository.CirculationAttachmentRepository;
import com.mannschaft.app.circulation.repository.CirculationDocumentRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.common.storage.quota.StorageFeatureType;
import com.mannschaft.app.common.storage.quota.StorageQuotaService;
import com.mannschaft.app.common.storage.quota.StorageScopeType;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** 回覧の添付の登録のうち、DB で行う部分の単体テスト（CMP-261227-0758）。流れ全体は IT で確かめる。 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CirculationAttachmentRegistrar 単体テスト")
class CirculationAttachmentRegistrarTest {

    private static final Long DOCUMENT_ID = 100L;
    private static final Long SCOPE_ID = 1L;
    private static final Long USER_ID = 10L;
    private static final Long ATTACHMENT_ID = 501L;
    private static final String CONFIRMED_KEY = "circulation/TEAM/1/100/uuid";
    private static final String TEMPORARY_KEY = "tmp/" + CONFIRMED_KEY;

    @Mock private CirculationDocumentRepository documentRepository;
    @Mock private CirculationAttachmentRepository attachmentRepository;
    @Mock private CirculationMapper circulationMapper;
    @Mock private ScopeContentAccessGate scopeContentAccessGate;
    @Mock private ContentVisibilityChecker contentVisibilityChecker;
    @Mock private StorageAclService storageAclService;
    @Mock private StorageQuotaService storageQuotaService;
    @Mock private R2StorageService r2StorageService;
    @InjectMocks private CirculationAttachmentRegistrar registrar;

    @Test
    @DisplayName("登録は台帳を確定キーで束縛し、件数と使用量を加算する")
    void 登録を確定する() {
        CirculationDocumentEntity document = document("TEAM", USER_ID);
        CirculationAttachmentEntity saved = attachment();
        AttachmentResponse response = response();
        given(documentRepository.findByIdForUpdate(DOCUMENT_ID)).willReturn(Optional.of(document));
        given(contentVisibilityChecker.canView(ReferenceType.CIRCULATION_DOCUMENT, DOCUMENT_ID, USER_ID))
                .willReturn(true);
        given(attachmentRepository.save(any(CirculationAttachmentEntity.class))).willReturn(saved);
        given(circulationMapper.toAttachmentResponse(saved)).willReturn(response);

        AttachmentResponse result = registrar.register(DOCUMENT_ID, USER_ID, CONFIRMED_KEY, request());

        assertThat(result).isSameAs(response);
        assertThat(document.getAttachmentCount()).isEqualTo(1);
        verify(storageAclService).claimPendingAs(TEMPORARY_KEY, CONFIRMED_KEY, USER_ID, StorageAclScope.team(SCOPE_ID),
                new StorageAclContentReference("CIRCULATION_DOCUMENT", DOCUMENT_ID.toString()),
                new StorageAclAttachmentBinding("CIRCULATION_ATTACHMENT", ATTACHMENT_ID.toString()));
        verify(storageQuotaService).recordUploadWithinQuota(StorageScopeType.TEAM, SCOPE_ID, 1024L,
                StorageFeatureType.CIRCULATION, "circulation_attachments", ATTACHMENT_ID, USER_ID);
    }

    @Test
    @DisplayName("個人の回覧は、台帳も使用量も作成者の個人スコープへ計上する")
    void 個人の回覧の計上先() {
        given(documentRepository.findByIdForUpdate(DOCUMENT_ID)).willReturn(Optional.of(document("PERSONAL", USER_ID)));
        given(contentVisibilityChecker.canView(ReferenceType.CIRCULATION_DOCUMENT, DOCUMENT_ID, USER_ID))
                .willReturn(true);
        given(attachmentRepository.save(any(CirculationAttachmentEntity.class))).willReturn(attachment());

        registrar.register(DOCUMENT_ID, USER_ID, CONFIRMED_KEY, request());

        verify(storageAclService).claimPendingAs(TEMPORARY_KEY, CONFIRMED_KEY, USER_ID,
                StorageAclScope.personal(USER_ID),
                new StorageAclContentReference("CIRCULATION_DOCUMENT", DOCUMENT_ID.toString()),
                new StorageAclAttachmentBinding("CIRCULATION_ATTACHMENT", ATTACHMENT_ID.toString()));
        verify(storageQuotaService).recordUploadWithinQuota(StorageScopeType.PERSONAL, USER_ID, 1024L,
                StorageFeatureType.CIRCULATION, "circulation_attachments", ATTACHMENT_ID, USER_ID);
    }

    @Test
    @DisplayName("読めるが作成者でも管理権限者でもない相手は COMMON_002")
    void 管理できない相手は拒否する() {
        given(documentRepository.findByIdForUpdate(DOCUMENT_ID)).willReturn(Optional.of(
                document("TEAM", 99L).toBuilder().status(com.mannschaft.app.circulation.CirculationStatus.ACTIVE)
                        .build()));
        given(contentVisibilityChecker.canView(ReferenceType.CIRCULATION_DOCUMENT, DOCUMENT_ID, USER_ID))
                .willReturn(true);

        assertThatThrownBy(() -> registrar.register(DOCUMENT_ID, USER_ID, CONFIRMED_KEY, request()))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002));
        verifyNoInteractions(storageAclService, storageQuotaService);
    }

    @Test
    @DisplayName("文書が無ければ DOCUMENT_NOT_FOUND")
    void 文書が無い() {
        given(documentRepository.findByIdForUpdate(DOCUMENT_ID)).willReturn(Optional.empty());

        assertThatThrownBy(() -> registrar.register(DOCUMENT_ID, USER_ID, CONFIRMED_KEY, request()))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(CirculationErrorCode.DOCUMENT_NOT_FOUND));
    }

    @Test
    @DisplayName("後始末は、同じキーの登録済みの添付があれば実体を消さずにそれを返す")
    void 登録済みなら消さない() {
        AttachmentResponse response = response();
        given(documentRepository.findByIdForUpdate(DOCUMENT_ID)).willReturn(Optional.of(document("TEAM", USER_ID)));
        given(attachmentRepository.findByDocumentIdOrderByCreatedAtAsc(DOCUMENT_ID)).willReturn(List.of(attachment()));
        given(circulationMapper.toAttachmentResponse(any(CirculationAttachmentEntity.class))).willReturn(response);

        assertThat(registrar.discardUnlessRegistered(DOCUMENT_ID, CONFIRMED_KEY)).containsSame(response);
        verify(r2StorageService, never()).delete(anyString());
    }

    @Test
    @DisplayName("後始末は、登録済みの添付が無ければコピー先を消す（回覧が削除済みのときも）")
    void 未登録なら消す() {
        given(documentRepository.findByIdForUpdate(DOCUMENT_ID)).willReturn(Optional.empty());

        assertThat(registrar.discardUnlessRegistered(DOCUMENT_ID, CONFIRMED_KEY)).isEmpty();
        verify(r2StorageService).delete(CONFIRMED_KEY);
    }

    private static CirculationDocumentEntity document(String scopeType, Long createdBy) {
        return CirculationDocumentEntity.builder().id(DOCUMENT_ID).scopeType(scopeType).scopeId(SCOPE_ID)
                .createdBy(createdBy).title("文書").body("本文").build();
    }

    private static CirculationAttachmentEntity attachment() {
        return CirculationAttachmentEntity.builder().id(ATTACHMENT_ID).documentId(DOCUMENT_ID).fileKey(CONFIRMED_KEY)
                .originalFilename("f.pdf").fileSize(1024L).mimeType("application/pdf").build();
    }

    private static AttachmentResponse response() {
        return new AttachmentResponse(ATTACHMENT_ID, DOCUMENT_ID, CONFIRMED_KEY, "f.pdf", 1024L, "application/pdf",
                null);
    }

    private static CreateAttachmentRequest request() {
        return new CreateAttachmentRequest(TEMPORARY_KEY, "f.pdf", 1024L, "application/pdf");
    }
}
