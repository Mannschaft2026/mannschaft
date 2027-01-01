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
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.common.storage.quota.StorageQuotaService;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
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

    /**
     * 保存先のコピーの前に一通り検査し、通らない要求ではコピーしないようにする。確定の判定は {@link #register}。
     *
     * <p>最初の照会で文書の行をロックし、確定の途中の先行の登録の決着を待ってから検査する。ロックを取らないと、
     * 先行が台帳を束縛して未コミットのまま期限を越えたとき、古い「保留・期限切れ」を読んで
     * {@code STORAGE_007} で断り、呼び出し側が「登録されていない」とみなした添付が後から確定する。
     * ここでは保存先と通信せず、ロックはこのメソッドのトランザクションが終わる（コピーを始める前）と外れる。
     * ロックの順は {@link #register} と同じ。まだロックしていない（コピー中の）先行は待たない。</p>
     *
     * @return 同じ一時キーで登録済みの添付（無ければ空＝コピーして登録する）
     */
    @Transactional
    public Optional<AttachmentResponse> preflight(Long documentId, Long actorId, CreateAttachmentRequest request) {
        CirculationDocumentEntity document = documentRepository.findByIdForUpdate(documentId).orElse(null);
        CirculationAttachmentRules.requireManager(document, actorId, scopeContentAccessGate, contentVisibilityChecker);
        CirculationAttachmentRules.requireAddable(document);
        List<CirculationAttachmentEntity> attachments =
                attachmentRepository.findByDocumentIdOrderByCreatedAtAsc(documentId);
        String temporaryKey = request.getFileKey();
        Optional<AttachmentResponse> registered = findByTemporaryKey(attachments, temporaryKey);
        if (registered.isPresent()) {
            return registered;
        }
        CirculationAttachmentRules.requireWithinLimits(attachments, request.getMimeType(), request.getFileSize());
        String presignedType = storageAclService.requirePendingContentType(temporaryKey, actorId,
                CirculationAttachmentStorage.aclScope(document), CirculationAttachmentStorage.aclParent(documentId));
        if (!presignedType.equals(request.getMimeType())) {
            throw new BusinessException(CirculationErrorCode.ATTACHMENT_OBJECT_MISMATCH);
        }
        CirculationAttachmentStorage.checkQuota(storageQuotaService, document, request.getFileSize());
        return Optional.empty();
    }

    /**
     * 文書の行をロックし、最新の状態で検査し直してから、添付の行・台帳の束縛・使用量・件数を1つの取引で確定する。
     * 同じ一時キーが先に登録されていれば、その添付を返す（再送に冪等）。
     *
     * @param confirmedKey この試行がコピーした確定キー（{@link CirculationAttachmentStorage#newConfirmedKey}）
     */
    @Transactional
    public AttachmentResponse register(Long documentId, Long actorId, String confirmedKey,
                                       CreateAttachmentRequest request) {
        CirculationDocumentEntity document = documentRepository.findByIdForUpdate(documentId).orElse(null);
        CirculationAttachmentRules.requireManager(document, actorId, scopeContentAccessGate, contentVisibilityChecker);
        CirculationAttachmentRules.requireAddable(document);
        List<CirculationAttachmentEntity> attachments =
                attachmentRepository.findByDocumentIdOrderByCreatedAtAsc(documentId);
        Optional<AttachmentResponse> registered = findByTemporaryKey(attachments, request.getFileKey());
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

    /** 未削除の回覧に、この一時キーから登録済みの添付があれば返す。 */
    @Transactional
    public Optional<AttachmentResponse> findRegistered(Long documentId, String temporaryKey) {
        return documentRepository.findById(documentId).flatMap(document -> findByTemporaryKey(
                attachmentRepository.findByDocumentIdOrderByCreatedAtAsc(documentId), temporaryKey));
    }

    /**
     * 登録の失敗の後始末のための確認。先行の登録が決着するのを待ってから、この確定キーが登録済みかを返す。
     *
     * <p>COMMIT の応答が失われた時点では、DB 側のトランザクションが未決着のことがある。通常の SELECT は待たずに
     * 「未登録」を返すため、{@link #register} が最初にロックする文書の行を、同じく最初の照会でロックして待つ。
     * ロックの後の SELECT には決着の結果が見える。ロック待ちの時間切れなどは例外になる（呼び出し側は実体を残す）。</p>
     *
     * <p>論理削除済みの回覧は空を返す。ロックの対象からは外れても、行は主キーで照合するので未決着の登録は待つ。
     * 削除済みの回覧の添付の実体は回覧の削除が消すため、呼び出し側がコピー先を消してよい。</p>
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<AttachmentResponse> findSettledRegistration(Long documentId, String confirmedKey) {
        return documentRepository.findByIdForUpdate(documentId).flatMap(document ->
                attachmentRepository.findByDocumentIdOrderByCreatedAtAsc(documentId).stream()
                        .filter(attachment -> attachment.getFileKey().equals(confirmedKey))
                        .findFirst().map(circulationMapper::toAttachmentResponse));
    }

    private Optional<AttachmentResponse> findByTemporaryKey(List<CirculationAttachmentEntity> attachments,
                                                            String temporaryKey) {
        String confirmedFolder = CirculationAttachmentStorage.confirmedFolderOf(temporaryKey);
        return attachments.stream().filter(attachment -> attachment.getFileKey().startsWith(confirmedFolder))
                .findFirst().map(circulationMapper::toAttachmentResponse);
    }
}
