package com.mannschaft.app.circulation.service;

import com.mannschaft.app.circulation.entity.CirculationDocumentEntity;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.StorageErrorCode;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.quota.StorageFeatureType;
import com.mannschaft.app.common.storage.quota.StorageQuotaService;
import com.mannschaft.app.common.storage.quota.StorageScopeType;

import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 回覧の添付が保存先・登録台帳（{@code storage_acls}）・容量の契約を指すときの<b>唯一の対応表</b>（CMP-261227-0758）。
 *
 * <p>キーは2つに分ける。署名付きアップロード URL が指すのは一時キー
 * {@code tmp/circulation/{scopeType}/{scopeId}/{documentId}/{uuid}} で、登録時にサーバーが、先頭の {@code tmp/} を除いた
 * 下に<b>登録の試行ごとの新しい UUID</b>を足した確定キーへコピーする。利用者が書き込める URL が確定キーを指すことは無く、
 * 同じ一時キーの登録が重なっても互いのコピー先に触れないので、登録した後に中身が変わることは無い。</p>
 */
final class CirculationAttachmentStorage {

    private static final String TEMPORARY_PREFIX = "tmp/";
    private static final String CONFIRMED_ROOT = "circulation/";
    private static final Pattern TEMPORARY_KEY =
            Pattern.compile(TEMPORARY_PREFIX + "(" + CONFIRMED_ROOT + "[^/]+/[^/]+/[^/]+/[^/]+)");

    /** 使用量ログの参照先テーブル名（docs/cross-cutting/storage_quota.md）。 */
    private static final String QUOTA_REFERENCE_TYPE = "circulation_attachments";

    private CirculationAttachmentStorage() {
    }

    /** アップロード先の新しい一時キー。 */
    static String newTemporaryKey(CirculationDocumentEntity document) {
        return TEMPORARY_PREFIX + CONFIRMED_ROOT + document.getScopeType() + "/" + document.getScopeId() + "/"
                + document.getId() + "/" + UUID.randomUUID();
    }

    /** この一時キーの確定キーがすべて入る階層（末尾は {@code /}）。一時キーの形でなければ、台帳に無いキーと同じ扱いにする。 */
    static String confirmedFolderOf(String temporaryKey) {
        Matcher matcher = TEMPORARY_KEY.matcher(temporaryKey);
        if (!matcher.matches()) {
            throw new BusinessException(StorageErrorCode.ACL_NOT_FOUND);
        }
        return matcher.group(1) + "/";
    }

    /** 登録の1回の試行だけが使う、新しい確定キー。 */
    static String newConfirmedKey(String temporaryKey) {
        return confirmedFolderOf(temporaryKey) + UUID.randomUUID();
    }

    static StorageAclScope aclScope(CirculationDocumentEntity document) {
        return switch (document.getScopeType()) {
            case "TEAM" -> StorageAclScope.team(document.getScopeId());
            case "ORGANIZATION" -> StorageAclScope.organization(document.getScopeId());
            case "PERSONAL" -> StorageAclScope.personal(document.getCreatedBy());
            default -> throw unsupportedScope(document);
        };
    }

    static StorageAclContentReference aclParent(Long documentId) {
        return new StorageAclContentReference("CIRCULATION_DOCUMENT", documentId.toString());
    }

    static StorageAclAttachmentBinding aclBinding(Long attachmentId) {
        return new StorageAclAttachmentBinding("CIRCULATION_ATTACHMENT", attachmentId.toString());
    }

    /** 契約の容量に収まるかを確かめる（presign・コピー前の目安。確定は {@link #recordUpload} が行う）。 */
    static void checkQuota(StorageQuotaService quotaService, CirculationDocumentEntity document, long fileSize) {
        quotaService.checkQuota(quotaScopeType(document), quotaScopeId(document), fileSize);
    }

    /** 契約行のロックの下で容量を判定し、添付1件分を加算する。 */
    static void recordUpload(StorageQuotaService quotaService, CirculationDocumentEntity document,
                             Long attachmentId, long fileSize, Long actorId) {
        quotaService.recordUploadWithinQuota(quotaScopeType(document), quotaScopeId(document), fileSize,
                StorageFeatureType.CIRCULATION, QUOTA_REFERENCE_TYPE, attachmentId, actorId);
    }

    /** 添付1件分を減算する。容量に計上していない過去の添付なら何もしない。 */
    static void recordDeletion(StorageQuotaService quotaService, CirculationDocumentEntity document,
                               Long attachmentId, Long actorId) {
        quotaService.recordDeletionIfCounted(quotaScopeType(document), quotaScopeId(document),
                StorageFeatureType.CIRCULATION, QUOTA_REFERENCE_TYPE, attachmentId, actorId);
    }

    private static StorageScopeType quotaScopeType(CirculationDocumentEntity document) {
        return switch (document.getScopeType()) {
            case "TEAM" -> StorageScopeType.TEAM;
            case "ORGANIZATION" -> StorageScopeType.ORGANIZATION;
            case "PERSONAL" -> StorageScopeType.PERSONAL;
            default -> throw unsupportedScope(document);
        };
    }

    /** 個人の契約は {@code users.id} を指す。個人の回覧の持ち主は、ACL と同じく作成者とする。 */
    private static Long quotaScopeId(CirculationDocumentEntity document) {
        return "PERSONAL".equals(document.getScopeType()) ? document.getCreatedBy() : document.getScopeId();
    }

    private static IllegalArgumentException unsupportedScope(CirculationDocumentEntity document) {
        return new IllegalArgumentException("Unsupported circulation storage scope: " + document.getScopeType());
    }
}
