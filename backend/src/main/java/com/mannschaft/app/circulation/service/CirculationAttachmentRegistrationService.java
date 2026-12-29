package com.mannschaft.app.circulation.service;

import com.mannschaft.app.circulation.CirculationErrorCode;
import com.mannschaft.app.circulation.dto.AttachmentResponse;
import com.mannschaft.app.circulation.dto.CreateAttachmentRequest;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.R2StorageService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Optional;

/**
 * 回覧の添付の登録（presign → PUT の後の確定。CMP-261227-0758）。
 *
 * <p>保存先への問い合わせ・コピーの間に DB の接続とロックを握らないよう、このクラスはトランザクションを開かず、
 * DB の手順だけを {@link CirculationAttachmentRegistrar} の短いトランザクションに任せる。トランザクションの中から
 * 呼ばないこと。</p>
 *
 * <ol>
 *   <li>権限・状態・上限・台帳・容量を検査する（通らない要求ではコピーしない）</li>
 *   <li>一時側の実体の大きさを確かめ、確定キーへコピーし、コピー後の大きさも確かめる</li>
 *   <li>文書の行のロックの下で検査し直し、登録を確定する。確定できなければコピー先を消す</li>
 *   <li>確定した後に確定キーの実体を確かめ、無ければ一時側からコピーし直す（{@link #ensureConfirmedObject}）</li>
 *   <li>最後に一時側を消す</li>
 * </ol>
 *
 * <p>4 と 5 の順が、同じ fileKey の同時登録で実体を失わないための要。2つの要求 A・B は同じ確定キーへコピーするので、
 * A が登録に失敗して後始末でコピー先を消した後に、B が登録を確定し得る。A の後始末と B の確定は文書の行のロックで
 * 直列になり、登録済みの行があれば後始末は消さない。よって B の確定より後に確定キーが消えることは無く、確定後に一度
 * 確かめれば足りる。一時側はその確認まで残っているので、コピーし直せる。確認の前に落ちた場合も、同じ fileKey の再送が
 * 登録済みの添付を見つけて 4 からやり直す。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CirculationAttachmentRegistrationService {

    private final CirculationAttachmentRegistrar registrar;
    private final R2StorageService r2StorageService;

    /**
     * アップロード済みのファイルを添付として登録する。同じ fileKey の再送には登録済みの添付を返す。
     *
     * @param documentId 文書 ID（スコープの中身を読めるかは入口で確認済みであること）
     * @param actorId    操作者
     * @param request    presign が返した一時キーと、ファイルの名前・大きさ・形式
     * @return 登録した添付（fileKey は確定キー）
     */
    public AttachmentResponse register(Long documentId, Long actorId, CreateAttachmentRequest request) {
        String temporaryKey = request.getFileKey();
        CirculationAttachmentRegistrar.Preflight preflight = registrar.preflight(documentId, actorId, request);
        AttachmentResponse registered = preflight.registered().orElseGet(() ->
                copyAndRegister(documentId, actorId, preflight.confirmedKey(), request));
        ensureConfirmedObject(documentId, temporaryKey, registered);
        deleteTemporaryObject(temporaryKey);
        return registered;
    }

    private AttachmentResponse copyAndRegister(Long documentId, Long actorId, String confirmedKey,
                                               CreateAttachmentRequest request) {
        String temporaryKey = request.getFileKey();
        long fileSize = request.getFileSize();
        try {
            requireUploadedObject(temporaryKey, fileSize);
        } catch (RuntimeException e) {
            // 同じキーの別の要求が登録を終えて一時側を消した直後なら、その添付を返す
            return registrar.findRegistered(documentId, confirmedKey).orElseThrow(() -> e);
        }
        try {
            copyToConfirmed(temporaryKey, confirmedKey, fileSize);
        } catch (RuntimeException e) {
            return discardCopy(documentId, confirmedKey, e).orElseThrow(() -> e);
        }
        try {
            return registrar.register(documentId, actorId, confirmedKey, request);
        } catch (RuntimeException e) {
            discardCopy(documentId, confirmedKey, e);
            throw e;
        }
    }

    /** 登録が確定した添付の実体が確定キーにあることを確かめ、無ければ一時側から戻す。 */
    private void ensureConfirmedObject(Long documentId, String temporaryKey, AttachmentResponse registered) {
        String confirmedKey = registered.getFileKey();
        if (r2StorageService.objectExists(confirmedKey)) {
            return;
        }
        log.warn("登録した添付の実体が無いためコピーし直す: documentId={}, attachmentId={}",
                documentId, registered.getId());
        try {
            requireUploadedObject(temporaryKey, registered.getFileSize());
            copyToConfirmed(temporaryKey, confirmedKey, registered.getFileSize());
        } catch (RuntimeException e) {
            // 同時に来た同じ要求がコピーし直して一時側を消した場合は、実体がそろっているので成功とする
            if (!r2StorageService.objectExists(confirmedKey)
                    || r2StorageService.getObjectSize(confirmedKey) != registered.getFileSize()) {
                throw e;
            }
        }
        // 欠けていた理由が添付や回覧の削除だったなら、戻した実体を残さない
        registrar.discardUnlessRegistered(documentId, confirmedKey);
    }

    private void requireUploadedObject(String temporaryKey, long expectedSize) {
        if (!r2StorageService.objectExists(temporaryKey)
                || r2StorageService.getObjectSize(temporaryKey) != expectedSize) {
            throw new BusinessException(CirculationErrorCode.ATTACHMENT_OBJECT_MISMATCH);
        }
    }

    private void copyToConfirmed(String temporaryKey, String confirmedKey, long expectedSize) {
        r2StorageService.copyObject(temporaryKey, confirmedKey);
        // 一時側は確認の後でも同じ URL で上書きできるので、コピーした後の実体でも確かめる
        if (r2StorageService.getObjectSize(confirmedKey) != expectedSize) {
            throw new BusinessException(CirculationErrorCode.ATTACHMENT_OBJECT_MISMATCH);
        }
    }

    /** コピー先の後始末。後始末の失敗は記録し、呼び出し元には元の失敗を返す。 */
    private Optional<AttachmentResponse> discardCopy(Long documentId, String confirmedKey, RuntimeException cause) {
        try {
            return registrar.discardUnlessRegistered(documentId, confirmedKey);
        } catch (RuntimeException cleanupFailure) {
            log.error("登録できなかった添付のコピー先を消せませんでした: documentId={}, fileKey={}",
                    documentId, confirmedKey, cleanupFailure);
            cause.addSuppressed(cleanupFailure);
            return Optional.empty();
        }
    }

    /** 登録は済んでいるので、一時側を消せなくても登録は成功とする（残っても配布には使われず、使用量にも数えない）。 */
    private void deleteTemporaryObject(String temporaryKey) {
        try {
            r2StorageService.delete(temporaryKey);
        } catch (RuntimeException e) {
            log.warn("登録済みの添付の一時側を消せませんでした: fileKey={}", temporaryKey, e);
        }
    }
}
