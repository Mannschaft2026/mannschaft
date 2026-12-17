package com.mannschaft.app.activity.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.activity.ActivityErrorCode;
import com.mannschaft.app.activity.ActivityScopeType;
import com.mannschaft.app.activity.dto.ActivityAttachmentDownloadUrlResponse;
import com.mannschaft.app.activity.dto.ActivityAttachmentResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.filesharing.dto.ScopedSharedFileView;
import com.mannschaft.app.filesharing.dto.SharedFileDownloadUrlResponse;
import com.mannschaft.app.filesharing.service.SharedFileScopedAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 活動記録の添付の閲覧と、添付の検証（CMP-261201-2347 陣 A4-5 T7。F06.4 §添付ファイル）。
 *
 * <p>閲覧は「活動記録の正準認可（{@link ActivityDetailService#requireReadableAttachments}。詳細と同じ 403/404、
 * metadata 例外は渡さない）」AND「記録の添付（保存順の先頭 {@value #MAX_ATTACHMENTS} 件）に含まれる」AND
 * 「ファイルのフォルダのスコープが記録のスコープと一致する」AND「ファイル共有の ACL」。記録の認可を通るまで
 * ファイル側を照会しない。汎用のファイル共有 API（{@code /api/v1/files/*}。先行リリースでは閉鎖中）を開けずに、
 * 範囲内の活動記録の口から添付だけを見せる。</p>
 *
 * <p>作成・更新の検証（重複は 400、別スコープ・不在・閲覧できないファイルは 403）は、トランザクションの外
 * （Controller 前段）で呼ぶ。ファイル側の在籍照会を活動記録の tx 入口から到達させない（D-3T）。</p>
 *
 * <p>保存済みの添付の読み方（一覧と DL で同じ対象集合）: {@code {"file_ids":[...]}} の配列を保存順に読み、
 * 正の整数でない要素（null・0 以下・数値以外）を除き、重複は最初の 1 つだけを残し、先頭 {@value #MAX_ATTACHMENTS} 件で打ち切る。
 * 検証が入る前に保存された 11 件以上のデータでも、無制限にファイルを照会しない。</p>
 */
@Service
@RequiredArgsConstructor
public class ActivityAttachmentService {

    /** 1 記録あたりの添付の上限（F06.4 §attachments）。 */
    public static final int MAX_ATTACHMENTS = 10;

    private final ActivityDetailService details;
    private final ActivityScopeAccessGuard scopeGuard;
    private final SharedFileScopedAccess scopedFiles;
    private final ObjectMapper objectMapper;

    /** 添付のメタを保存順で一括で返す。見られない添付は {@code available=false}（名前なし）。 */
    public List<ActivityAttachmentResponse> list(Long activityId, Long userId) {
        var record = details.requireReadableAttachments(activityId, userId);
        List<Long> fileIds = storedFileIds(record.attachments());
        if (fileIds.isEmpty()) {
            return List.of();
        }
        return scopedFiles.viewInScope(record.scopeType().name(), record.scopeId(), fileIds, userId).stream()
                .map(view -> new ActivityAttachmentResponse(view.fileId(), view.available(), view.name(),
                        view.downloadDisabled()))
                .toList();
    }

    /**
     * 添付の DL 用署名 URL を返す。記録の添付に無い fileId は 404 {@code ACTIVITY_027}（URL を発行しない）。
     * 一覧の後に添付が解除された・権限が剝奪された場合も、ここで改めて認可する。
     */
    public ActivityAttachmentDownloadUrlResponse downloadUrl(Long activityId, Long fileId, Long userId) {
        var record = details.requireReadableAttachments(activityId, userId);
        if (!storedFileIds(record.attachments()).contains(fileId)) {
            throw new BusinessException(ActivityErrorCode.ATTACHMENT_NOT_FOUND);
        }
        SharedFileDownloadUrlResponse url = scopedFiles.presignDownloadInScope(
                record.scopeType().name(), record.scopeId(), fileId, userId);
        return new ActivityAttachmentDownloadUrlResponse(url.downloadUrl(), url.expiresInSeconds());
    }

    /**
     * 作成時の添付の検証（{@code fileIds} が null・空なら何もしない）。
     *
     * <p>添付を照合する前に、作成と同じスコープの書き込み認可（{@link ActivityScopeAccessGuard#checkMembershipForWrite}）を
     * 通す。非メンバーや解決対象外スコープ（COMMITTEE）は、添付の有無にかかわらず従来どおり 403 {@code COMMON_002}。
     * 書けない人に添付の可否を答えない。</p>
     */
    public void requireAttachableForCreate(ActivityScopeType scopeType, Long scopeId, List<Long> fileIds, Long userId) {
        if (fileIds == null || fileIds.isEmpty()) {
            return;
        }
        scopeGuard.checkMembershipForWrite(userId, scopeType, scopeId);
        requireAttachable(scopeType, scopeId, fileIds, userId);
    }

    /**
     * 更新時の添付の検証。省略・null（既存を保持）と {@code []}（解除）は検証しない。
     * 記録の編集認可（作者・管理者）を先に通し、編集できない人に添付の可否を答えない。
     */
    public void requireAttachableForUpdate(Long activityId, List<Long> fileIds, Long userId) {
        if (fileIds == null || fileIds.isEmpty()) {
            return;
        }
        var record = details.requireEditableAttachments(activityId, userId);
        requireAttachable(record.scopeType(), record.scopeId(), fileIds, userId);
    }

    private void requireAttachable(ActivityScopeType scopeType, Long scopeId, List<Long> fileIds, Long userId) {
        if (fileIds == null || fileIds.isEmpty()) {
            return;
        }
        // 件数・null 要素・0 以下は DTO の Bean Validation（400）で弾いた後に呼ばれる。
        if (new LinkedHashSet<>(fileIds).size() != fileIds.size()) {
            throw new BusinessException(ActivityErrorCode.ATTACHMENT_DUPLICATED);
        }
        boolean allAvailable = scopedFiles.viewInScope(scopeType.name(), scopeId, fileIds, userId).stream()
                .allMatch(ScopedSharedFileView::available);
        if (!allAvailable) {
            throw new BusinessException(ActivityErrorCode.ATTACHMENT_NOT_ALLOWED);
        }
    }

    /** 保存済みの添付 JSON から、一覧と DL の対象集合（保存順・重複なし・先頭 10 件）を読む。 */
    List<Long> storedFileIds(String attachments) {
        if (attachments == null || attachments.isBlank()) {
            return List.of();
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(attachments);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("活動記録の attachments が JSON として読めない", e);
        }
        JsonNode array = root == null ? null : root.get("file_ids");
        if (array == null || !array.isArray()) {
            throw new IllegalStateException("活動記録の attachments に file_ids 配列が無い");
        }
        Set<Long> ids = new LinkedHashSet<>();
        for (JsonNode node : array) {
            if (ids.size() == MAX_ATTACHMENTS) {
                break;
            }
            if (node.isIntegralNumber() && node.canConvertToLong() && node.asLong() > 0) {
                ids.add(node.asLong());
            }
        }
        return List.copyOf(ids);
    }
}
