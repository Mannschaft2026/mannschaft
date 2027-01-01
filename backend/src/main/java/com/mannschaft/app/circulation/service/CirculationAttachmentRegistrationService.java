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
 * <p>保存先への問い合わせ・コピー・削除の間に DB の接続とロックを握らないよう、このクラスはトランザクションを開かず、
 * DB の手順だけを {@link CirculationAttachmentRegistrar} の短いトランザクションに任せる。トランザクションの中から
 * 呼ばないこと。</p>
 *
 * <ol>
 *   <li>権限・状態・上限・台帳・容量を検査する（通らない要求ではコピーしない）</li>
 *   <li>一時側の実体の大きさを確かめ、<b>この試行だけの確定キー</b>へコピーし、コピー後の大きさも確かめる</li>
 *   <li>文書の行のロックの下で検査し直し、登録を確定する。同じ一時キーが登録済みなら、その添付を返す</li>
 *   <li>自分のコピーが登録されなければ消す。登録できたら一時側を消す</li>
 * </ol>
 *
 * <p>どの要求も自分だけのキーに書き、自分だけのキーを消すので、同じ一時キーの要求が何件重なっても、登録済みの実体は
 * 上書きも削除もされない。登録を確定した後に行うのは不要な実体の削除だけで、その失敗は登録の結果を変えない
 * （残った実体は配布には使われない）。</p>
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
        AttachmentResponse registered = registrar.preflight(documentId, actorId, request)
                .orElseGet(() -> copyAndRegister(documentId, actorId, request));
        deleteQuietly(request.getFileKey(), "登録済みの添付の一時側");
        return registered;
    }

    private AttachmentResponse copyAndRegister(Long documentId, Long actorId, CreateAttachmentRequest request) {
        String temporaryKey = request.getFileKey();
        String copiedKey = CirculationAttachmentStorage.newConfirmedKey(temporaryKey);
        try {
            copyVerified(temporaryKey, copiedKey, request.getFileSize());
        } catch (RuntimeException e) {
            deleteQuietly(copiedKey, "コピーを終えられなかったコピー先");
            // 同じ一時キーの別の要求が登録を終えて一時側を消した後なら、その添付を返す
            return findRegistered(documentId, temporaryKey, e).orElseThrow(() -> e);
        }
        AttachmentResponse registered;
        try {
            registered = registrar.register(documentId, actorId, copiedKey, request);
        } catch (RuntimeException e) {
            registered = settleFailedRegistration(documentId, copiedKey, e);
        }
        if (!registered.getFileKey().equals(copiedKey)) {
            deleteQuietly(copiedKey, "同じ一時キーが先に登録されていたコピー先");
        }
        return registered;
    }

    /**
     * 登録の失敗の後始末。コミットの応答だけが失われて実際には確定している（またはこれから確定する）ことがあるので、
     * 先行の決着を待って、自分のコピーが登録されていないのを確かめてから消す。確かめられなければ（ロック待ちの
     * 時間切れを含む）、登録済みの実体を消さないよう残して記録する。
     */
    private AttachmentResponse settleFailedRegistration(Long documentId, String copiedKey,
                                                        RuntimeException cause) {
        Optional<AttachmentResponse> committed;
        try {
            committed = registrar.findSettledRegistration(documentId, copiedKey);
        } catch (RuntimeException lookupFailure) {
            log.error("登録の成否を確かめられないためコピー先を残します: documentId={}, fileKey={}",
                    documentId, copiedKey, lookupFailure);
            cause.addSuppressed(lookupFailure);
            throw cause;
        }
        if (committed.isEmpty()) {
            deleteQuietly(copiedKey, "登録できなかったコピー先");
            throw cause;
        }
        return committed.get();
    }

    /**
     * コピーに失敗したときの確認。ロックを待たない: ここで消すのは登録していない自分のコピー先だけで、空でも元の
     * 失敗を返すにとどまる。別の要求が一時側を消すのは、登録の確定を確かめた後だけ。
     */
    private Optional<AttachmentResponse> findRegistered(Long documentId, String temporaryKey, RuntimeException cause) {
        try {
            return registrar.findRegistered(documentId, temporaryKey);
        } catch (RuntimeException lookupFailure) {
            cause.addSuppressed(lookupFailure);
            throw cause;
        }
    }

    private void copyVerified(String temporaryKey, String copiedKey, long expectedSize) {
        if (!r2StorageService.objectExists(temporaryKey)) {
            throw new BusinessException(CirculationErrorCode.ATTACHMENT_OBJECT_MISMATCH);
        }
        requireSize(temporaryKey, expectedSize);
        r2StorageService.copyObject(temporaryKey, copiedKey);
        // 一時側は確認の後でも同じ URL で上書きできるので、コピーした後の実体でも確かめる
        requireSize(copiedKey, expectedSize);
    }

    private void requireSize(String key, long expectedSize) {
        if (r2StorageService.getObjectSize(key) != expectedSize) {
            throw new BusinessException(CirculationErrorCode.ATTACHMENT_OBJECT_MISMATCH);
        }
    }

    /** 不要になった実体を消す。消せなくても、登録の結果（成功・元の失敗）は変えない。 */
    private void deleteQuietly(String key, String description) {
        try {
            r2StorageService.delete(key);
        } catch (RuntimeException e) {
            log.warn("不要になった実体を消せませんでした（{}）: fileKey={}", description, key, e);
        }
    }
}
