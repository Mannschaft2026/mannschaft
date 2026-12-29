package com.mannschaft.app.circulation.service;

import com.mannschaft.app.circulation.CirculationErrorCode;
import com.mannschaft.app.circulation.entity.CirculationAttachmentEntity;
import com.mannschaft.app.circulation.entity.CirculationDocumentEntity;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.storage.FileTypeValidator;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;

import java.util.List;

/**
 * 回覧の添付の追加・削除で共通の規則（CMP-261227-0758、F05.2）。
 *
 * <p>判定の順は 読取（404）→ 管理権限（403）→ 状態（409）→ 入力（400 / 413）→ 容量（409）。読めない相手に
 * 文書の状態や入力の可否を返さないため、呼び出し側もこの順で呼ぶ。要求の本文だけを見る DTO の検証（400）は
 * これより先に働くが、文書の有無によらず同じ応答なので、何も漏らさない。</p>
 */
final class CirculationAttachmentRules {

    static final int MAX_COUNT = 10;
    static final long MAX_FILE_SIZE = 20L * 1024 * 1024;
    static final long MAX_TOTAL_SIZE = 50L * 1024 * 1024;

    private CirculationAttachmentRules() {
    }

    /**
     * 添付を管理できるのは、文書を読める者のうち作成者本人とスコープの管理権限者（ADMIN / DEPUTY_ADMIN）。
     *
     * <p>読めない相手には存在しない文書と同じ {@code DOCUMENT_NOT_FOUND}、読めるが管理できない相手には
     * {@code COMMON_002}。SYSTEM_ADMIN は特別扱いしない（docs/security/03 §3.6）。スコープの中身を読めるかは、
     * 入口の {@link CirculationScopeAccessGuard} がトランザクションの外で確かめておくこと。</p>
     */
    static void requireManager(CirculationDocumentEntity document, Long actorUserId,
                               ScopeContentAccessGate accessGate, ContentVisibilityChecker visibilityChecker) {
        if (!CirculationReadAccess.canRead(document, actorUserId, accessGate, visibilityChecker)) {
            throw new BusinessException(CirculationErrorCode.DOCUMENT_NOT_FOUND);
        }
        if (!actorUserId.equals(document.getCreatedBy())
                && !CirculationReadAccess.canManage(accessGate, actorUserId,
                        document.getScopeType(), document.getScopeId())) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /** 添付を足せるのは下書きだけ（押印した時点の内容を後から変えない）。 */
    static void requireAddable(CirculationDocumentEntity document) {
        if (!document.isEditable()) {
            throw new BusinessException(CirculationErrorCode.INVALID_DOCUMENT_STATUS);
        }
    }

    /** 形式・1件の大きさ・件数・合計の上限。0 以下の大きさは DTO の検証（400）で先に拒否する。 */
    static void requireWithinLimits(List<CirculationAttachmentEntity> registered, String contentType, long fileSize) {
        if (!FileTypeValidator.ALLOWED_IMAGE_TYPES.contains(contentType)
                && !FileTypeValidator.ALLOWED_DOCUMENT_TYPES.contains(contentType)) {
            throw new BusinessException(CirculationErrorCode.ATTACHMENT_INVALID_CONTENT_TYPE);
        }
        if (fileSize > MAX_FILE_SIZE) {
            throw new BusinessException(CirculationErrorCode.ATTACHMENT_SIZE_EXCEEDED);
        }
        if (registered.size() >= MAX_COUNT) {
            throw new BusinessException(CirculationErrorCode.ATTACHMENT_LIMIT_EXCEEDED);
        }
        long total = registered.stream().mapToLong(CirculationAttachmentEntity::getFileSize).sum();
        if (total + fileSize > MAX_TOTAL_SIZE) {
            throw new BusinessException(CirculationErrorCode.ATTACHMENT_TOTAL_SIZE_EXCEEDED);
        }
    }
}
