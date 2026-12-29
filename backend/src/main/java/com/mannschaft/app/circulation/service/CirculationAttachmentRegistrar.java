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
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.common.storage.quota.StorageQuotaService;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

/**
 * 回覧の添付の登録のうち、DB のトランザクションで行う部分（CMP-261227-0758）。
 *
 * <p>全体の流れと、保存先への問い合わせ・コピーは {@link CirculationAttachmentRegistrationService} が
 * トランザクションの外で行う。{@code readOnly = true} は付けない（レプリカへ振り分けられ、直前の presign の台帳が
 * 未反映で 404 になる）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
class CirculationAttachmentRegistrar {

    private final CirculationDocumentRepository documentRepository;
    private final CirculationAttachmentRepository attachmentRepository;
    private final CirculationMapper circulationMapper;
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final ContentVisibilityChecker contentVisibilityChecker;
    private final StorageAclService storageAclService;
    private final StorageQuotaService storageQuotaService;
    private final R2StorageService r2StorageService;

    /**
     * コピーの前の検査の結果。
     *
     * @param confirmedKey 確定キー
     * @param registered   同じキーで登録済みの添付（無ければ空＝コピーして登録する）
     */
    record Preflight(String confirmedKey, Optional<AttachmentResponse> registered) {
    }

    /** ロックを取らずに一通り検査し、通らない要求で保存先のコピーをしないようにする。確定の判定は {@link #register}。 */
    @Transactional
    public Preflight preflight(Long documentId, Long actorId, CreateAttachmentRequest request) {
        CirculationDocumentEntity document = documentRepository.findById(documentId).orElse(null);
        CirculationAttachmentRules.requireManager(document, actorId, scopeContentAccessGate, contentVisibilityChecker);
        CirculationAttachmentRules.requireAddable(document);
        List<CirculationAttachmentEntity> attachments =
                attachmentRepository.findByDocumentIdOrderByCreatedAtAsc(documentId);
        String temporaryKey = request.getFileKey();
        String confirmedKey = CirculationAttachmentStorage.confirmedKeyOf(temporaryKey);
        Optional<AttachmentResponse> registered = findByKey(attachments, confirmedKey);
        if (registered.isPresent()) {
            return new Preflight(confirmedKey, registered);
        }
        CirculationAttachmentRules.requireWithinLimits(attachments, request.getMimeType(), request.getFileSize());
        String presignedType = storageAclService.requirePendingContentType(temporaryKey, actorId,
                CirculationAttachmentStorage.aclScope(document), CirculationAttachmentStorage.aclParent(documentId));
        if (!presignedType.equals(request.getMimeType())) {
            throw new BusinessException(CirculationErrorCode.ATTACHMENT_OBJECT_MISMATCH);
        }
        CirculationAttachmentStorage.checkQuota(storageQuotaService, document, request.getFileSize());
        return new Preflight(confirmedKey, Optional.empty());
    }

    /**
     * 文書の行をロックし、最新の状態で検査し直してから、添付の行・台帳の束縛・使用量・件数を1つの取引で確定する。
     * 同じキーが先に登録されていれば、その添付を返す（再送に冪等）。
     */
    @Transactional
    public AttachmentResponse register(Long documentId, Long actorId, String confirmedKey,
                                       CreateAttachmentRequest request) {
        CirculationDocumentEntity document = documentRepository.findByIdForUpdate(documentId).orElse(null);
        CirculationAttachmentRules.requireManager(document, actorId, scopeContentAccessGate, contentVisibilityChecker);
        CirculationAttachmentRules.requireAddable(document);
        List<CirculationAttachmentEntity> attachments =
                attachmentRepository.findByDocumentIdOrderByCreatedAtAsc(documentId);
        Optional<AttachmentResponse> registered = findByKey(attachments, confirmedKey);
        if (registered.isPresent()) {
            return registered.get();
        }
        long fileSize = request.getFileSize();
        CirculationAttachmentRules.requireWithinLimits(attachments, request.getMimeType(), fileSize);

        CirculationAttachmentEntity saved = attachmentRepository.save(CirculationAttachmentEntity.builder()
                .documentId(documentId)
                .fileKey(confirmedKey)
                .originalFilename(request.getOriginalFilename())
                .fileSize(fileSize)
                .mimeType(request.getMimeType())
                .build());
        storageAclService.claimPendingAs(request.getFileKey(), confirmedKey, actorId,
                CirculationAttachmentStorage.aclScope(document), CirculationAttachmentStorage.aclParent(documentId),
                CirculationAttachmentStorage.aclBinding(saved.getId()));
        document.incrementAttachmentCount();
        documentRepository.save(document);
        CirculationAttachmentStorage.recordUpload(storageQuotaService, document, saved.getId(), fileSize, actorId);

        log.info("添付ファイル追加: documentId={}, attachmentId={}", documentId, saved.getId());
        return circulationMapper.toAttachmentResponse(saved);
    }

    /** 未削除の回覧に、このキーで登録済みの添付があれば返す。 */
    @Transactional
    public Optional<AttachmentResponse> findRegistered(Long documentId, String confirmedKey) {
        return documentRepository.findById(documentId).flatMap(document -> findByKey(
                attachmentRepository.findByDocumentIdOrderByCreatedAtAsc(documentId), confirmedKey));
    }

    /**
     * 登録に至らなかったコピー先を消す。登録済みの添付（同じキーを別の要求が登録した）があれば消さずに返す。
     *
     * <p><b>保存先の削除を、文書の行のロックを持ったまま行う</b>（保存先とのやり取りはトランザクションの外、の唯一の例外）。
     * 確かめてからロックを放すと、消すまでの間に同じキーの別の要求が登録を確定し、登録済みの添付の実体を消し得る。
     * ロックの中で消せば、後から登録する要求は必ず削除の後にコミットし、コミット後の実体の確認で欠けに気づける。</p>
     */
    @Transactional
    public Optional<AttachmentResponse> discardUnlessRegistered(Long documentId, String confirmedKey) {
        Optional<AttachmentResponse> registered = documentRepository.findByIdForUpdate(documentId)
                .flatMap(document -> findByKey(
                        attachmentRepository.findByDocumentIdOrderByCreatedAtAsc(documentId), confirmedKey));
        if (registered.isEmpty()) {
            r2StorageService.delete(confirmedKey);
        }
        return registered;
    }

    private Optional<AttachmentResponse> findByKey(List<CirculationAttachmentEntity> attachments, String fileKey) {
        return attachments.stream().filter(attachment -> attachment.getFileKey().equals(fileKey)).findFirst()
                .map(circulationMapper::toAttachmentResponse);
    }
}
