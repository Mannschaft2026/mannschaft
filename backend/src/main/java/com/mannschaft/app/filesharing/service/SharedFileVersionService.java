package com.mannschaft.app.filesharing.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.filesharing.FileSharingErrorCode;
import com.mannschaft.app.filesharing.FileSharingMapper;
import com.mannschaft.app.filesharing.dto.CreateVersionRequest;
import com.mannschaft.app.filesharing.dto.FileVersionResponse;
import com.mannschaft.app.filesharing.entity.SharedFileEntity;
import com.mannschaft.app.filesharing.entity.SharedFileVersionEntity;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import com.mannschaft.app.filesharing.FileScopeType;
import com.mannschaft.app.filesharing.repository.SharedFileRepository;
import com.mannschaft.app.filesharing.repository.SharedFileVersionRepository;
import com.mannschaft.app.filesharing.repository.SharedFolderRepository;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * ファイルバージョンサービス。ファイルのバージョン管理を担当する。
 *
 * <p>F13 Phase 4-ε で容量に接続した。CMP-261217-0206 から、版の登録時は
 * {@link SharedFileQuotaService#recordVersionUploadWithinQuota}（契約行のロック後の値で上限を判定して加算）を呼ぶ。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class SharedFileVersionService {
    private final StorageAclService storageAclService;

    private final SharedFileVersionRepository versionRepository;
    private final SharedFileService fileService;
    private final FileSharingMapper fileSharingMapper;
    private final SharedFileQuotaService quotaService;
    private final AccessControlService accessControlService;
    /** F08.7.1 / 04: 大会フォルダ配下のバージョン操作に対する横断認可ゲート（大会以外は no-op）。 */
    private final FolderScopeAccessGuard folderScopeAccessGuard;
    /** CMP-261217-0206 S-6: フォルダ行の共有ロック。 */
    private final SharedFolderRepository folderRepository;
    /** CMP-261217-0206 S-6: ファイル行の排他ロック。 */
    private final SharedFileRepository fileRepository;
    /** CMP-261217-0206 S-6: ガードが読んだ古いファイルを外してからロック付きで取り直す。 */
    private final EntityManager entityManager;

    /**
     * ファイルの全バージョンを取得する。
     *
     * @param fileId ファイルID
     * @return バージョンレスポンスリスト
     */
    public List<FileVersionResponse> listVersions(Long fileId) {
        // F08.7.1 / 04 §3: 大会フォルダ配下のファイルバージョン一覧は閲覧認可を通す。
        folderScopeAccessGuard.checkFolderViewByFileId(fileId, SecurityUtils.getCurrentUserIdOrNull());
        List<SharedFileVersionEntity> versions = versionRepository.findByFileIdOrderByVersionNumberDesc(fileId);
        return fileSharingMapper.toVersionResponseList(versions);
    }

    /**
     * ファイルの特定バージョンを取得する。
     *
     * @param fileId        ファイルID
     * @param versionNumber バージョン番号
     * @return バージョンレスポンス
     */
    public FileVersionResponse getVersion(Long fileId, Integer versionNumber) {
        // F08.7.1 / 04 §3: 大会フォルダ配下のファイルバージョン詳細は閲覧認可を通す。
        folderScopeAccessGuard.checkFolderViewByFileId(fileId, SecurityUtils.getCurrentUserIdOrNull());
        SharedFileVersionEntity entity = versionRepository.findByFileIdAndVersionNumber(fileId, versionNumber)
                .orElseThrow(() -> new BusinessException(FileSharingErrorCode.VERSION_NOT_FOUND));
        return fileSharingMapper.toVersionResponse(entity);
    }

    /**
     * 新しいバージョンをアップロードする。
     *
     * <p>CMP-261217-0206 S-6（A8）: フォルダ行 FOR SHARE → ファイル行 FOR UPDATE（削除状態を確かめ直し、最新の版番号を
     * 読み直す）→ 版の INSERT・{@code current_version} の更新 → ACL claim →
     * {@link SharedFileQuotaService#recordVersionUploadWithinQuota}（契約行のロック後の値で上限を判定して加算）の順。
     * 目安の {@code checkFileQuota} は呼ばない（AC-24u）。ファイル削除（B6）と同じ順でロックを取るので循環しない（AC-37b）。</p>
     *
     * @param fileId  ファイルID
     * @param userId  アップロードユーザーID
     * @param request バージョン作成リクエスト
     * @return 作成されたバージョンレスポンス
     */
    @Transactional
    public FileVersionResponse createVersion(Long fileId, Long userId, CreateVersionRequest request) {
        // F08.7.1 / 04 §5: 大会フォルダ配下の新バージョンアップロードは編集認可を通す。
        folderScopeAccessGuard.checkFolderPostByFileId(fileId, userId);
        SharedFileEntity found = fileService.findFileOrThrow(fileId);

        // CMP-261217-0206 S-6: フォルダ行の共有ロック → ファイル行の排他ロック
        SharedFolderEntity folder = folderRepository.findByIdForShare(found.getFolderId())
                .orElseThrow(() -> new BusinessException(FileSharingErrorCode.FOLDER_NOT_FOUND));
        // ガードが先に読み込んだ古いインスタンスを外してから、ロックを掛けた読み取りで最新の行（版番号・@Version）を取り直す
        // （管理中のまま取り直すと、待機中に進んだ @Version との食い違いで StaleObjectStateException になる）
        entityManager.detach(found);
        SharedFileEntity fileEntity = fileRepository.findByIdForUpdate(fileId)
                .orElseThrow(() -> new BusinessException(FileSharingErrorCode.FILE_NOT_FOUND));
        checkManageFilesPermission(folder, userId);
        long fileSize = request.getFileSize() != null ? request.getFileSize() : 0L;

        int nextVersion = fileEntity.getCurrentVersion() + 1;

        SharedFileVersionEntity version = SharedFileVersionEntity.builder()
                .fileId(fileId)
                .versionNumber(nextVersion)
                .fileKey(request.getFileKey())
                .fileSize(request.getFileSize())
                .contentType(request.getContentType())
                .uploadedBy(userId)
                .comment(request.getComment())
                .build();

        SharedFileVersionEntity saved = versionRepository.save(version);
        StorageAclScope aclScope = SharedFileService.aclScope(
                folder.getScopeType(), SharedFileService.scopeIdOf(folder), userId);
        storageAclService.claimPending(request.getFileKey(), userId, aclScope,
                new StorageAclContentReference("SHARED_FOLDER", folder.getId().toString()),
                new StorageAclAttachmentBinding("SHARED_FILE_VERSION", saved.getId().toString()));

        fileEntity.updateToNewVersion(
                request.getFileKey(), request.getFileSize(), request.getContentType(), nextVersion);
        // fileEntity はトランザクション内で dirty checking により自動保存される

        // CMP-261217-0206: 契約行のロック後の値で上限を判定して加算する（超過は FILE_SHARING_016 で取引ごと巻き戻る）
        quotaService.recordVersionUploadWithinQuota(quotaService.resolveScope(folder), saved.getId(), fileSize, userId);

        log.info("ファイルバージョン作成: fileId={}, version={}", fileId, nextVersion);
        return fileSharingMapper.toVersionResponse(saved);
    }

    private void checkManageFilesPermission(SharedFolderEntity folder, Long userId) {
        String scopeType;
        Long scopeId;
        if (folder.getScopeType() == FileScopeType.TEAM) {
            scopeType = "TEAM";
            scopeId = folder.getTeamId();
        } else if (folder.getScopeType() == FileScopeType.ORGANIZATION) {
            scopeType = "ORGANIZATION";
            scopeId = folder.getOrganizationId();
        } else {
            return;
        }
        if (!accessControlService.isAdminOrAbove(userId, scopeId, scopeType)
                && "MEMBER".equals(accessControlService.resolveEffectiveRoleName(userId, scopeId, scopeType))
                && !accessControlService.hasPermission(userId, scopeId, scopeType, "MANAGE_FILES")) {
            throw new BusinessException(FileSharingErrorCode.INSUFFICIENT_PERMISSION);
        }
    }
}
