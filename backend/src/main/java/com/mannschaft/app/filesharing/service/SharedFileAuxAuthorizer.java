package com.mannschaft.app.filesharing.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.filesharing.FileSharingErrorCode;
import com.mannschaft.app.filesharing.entity.FilePermissionEntity;
import com.mannschaft.app.filesharing.entity.SharedFileCommentEntity;
import com.mannschaft.app.filesharing.entity.SharedFileEntity;
import com.mannschaft.app.filesharing.entity.SharedFileTagEntity;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import com.mannschaft.app.filesharing.repository.FilePermissionRepository;
import com.mannschaft.app.filesharing.repository.SharedFileCommentRepository;
import com.mannschaft.app.filesharing.repository.SharedFileRepository;
import com.mannschaft.app.filesharing.repository.SharedFileTagRepository;
import com.mannschaft.app.filesharing.repository.SharedFolderRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Objects;

/**
 * ファイル共有の付帯機能（タグ・ファイル権限・スター・コメントの更新／削除）の認可（CMP-261222-1602）。
 *
 * <p>判定の順は「閲覧認可 → 子リソース（tagId・commentId）をパスの fileId に縛って解決 → 書き込み・本人の判定」で揃える
 * （本陣裁定 2026-12-23）。</p>
 * <ul>
 *   <li>中身を見られない者（非所属者・他チーム／他組織の利用者・チームロールの無い SYSTEM_ADMIN・他人の個人フォルダ）:
 *       不在 ID と同一の 404（ファイル起点 {@code FILE_NOT_FOUND}、フォルダ起点 {@code FOLDER_NOT_FOUND}、
 *       権限 ID 起点 {@code PERMISSION_NOT_FOUND}）。</li>
 *   <li>最低可視ロール未満の所属者: 管理者・MANAGE_FILES の有無を問わず 403 {@code COMMON_002}（閲覧と同じ契約）。</li>
 *   <li>見られるが権限の無い所属者: 400 {@code INSUFFICIENT_PERMISSION}（マスター裁定 Q4）。</li>
 *   <li>管理者 = {@link SharedFolderAccessGuard#canWriteFiles}（ADMIN・DEPUTY_ADMIN・MANAGE_FILES を持つ MEMBER、個人フォルダは所有者）。
 *       タグ付与・ファイル権限の一覧／付与／削除は管理者だけ（Q1・Q5）。タグ削除は付けた本人＋管理者（Q1）。コメント編集は作者本人だけ（Q2）。
 *       コメント削除は作者＋管理者で、作者退会（user_id NULL）は管理者だけ（Q3）。スターの付与・解除は閲覧できる人（Q6）。</li>
 *   <li>大会系（TOURNAMENT / TOURNAMENT_DIVISION）: 従来の {@link FolderScopeAccessGuard} の判定をそのまま当てる（挙動不変）。</li>
 * </ul>
 *
 * <p>トランザクションを開かない Controller 前段の部品とする（{@link SharedFileReadAuthorizer} と同形）。{@code @Transactional} の
 * Service 内から在籍照会へ到達させると番人 D-3T の新規違反になるため。照会はすべて Repository（JPA）経由で行う。</p>
 */
@Component
@RequiredArgsConstructor
public class SharedFileAuxAuthorizer {

    /** ファイル権限の対象種別（大小文字を区別して厳格に受ける）。 */
    private enum PermissionTarget { FILE, FOLDER }

    private final SharedFileRepository fileRepository;
    private final SharedFolderRepository folderRepository;
    private final SharedFileTagRepository tagRepository;
    private final SharedFileCommentRepository commentRepository;
    private final FilePermissionRepository permissionRepository;
    private final SharedFolderAccessGuard folderAccessGuard;
    private final FolderScopeAccessGuard folderScopeAccessGuard;

    /**
     * タグ一覧・スターの付与／解除: ファイルの閲覧認可。
     */
    public void authorizeView(Long fileId, Long userId) {
        viewFile(fileId, userId);
    }

    /**
     * タグ付与: 閲覧認可のうえで管理者（書き込める人）だけ。
     */
    public void authorizeTagAdd(Long fileId, Long userId) {
        FileAndFolder target = viewFile(fileId, userId);
        if (target.tournament()) {
            return;
        }
        folderAccessGuard.authorizeFileWrite(target.folder(), userId, FileSharingErrorCode.FILE_NOT_FOUND);
    }

    /**
     * タグ削除: 閲覧認可 → パスのファイルに付いたタグ（無ければ {@code TAG_NOT_FOUND}）→ 付けた本人か管理者。
     */
    public void authorizeTagRemove(Long fileId, Long tagId, Long userId) {
        FileAndFolder target = viewFile(fileId, userId);
        if (target.tournament()) {
            return;
        }
        SharedFileTagEntity tag = tagRepository.findByIdAndFileId(tagId, fileId)
                .orElseThrow(() -> new BusinessException(FileSharingErrorCode.TAG_NOT_FOUND));
        if (Objects.equals(tag.getUserId(), userId) || folderAccessGuard.canWriteFiles(target.folder(), userId)) {
            return;
        }
        throw new BusinessException(FileSharingErrorCode.INSUFFICIENT_PERMISSION);
    }

    /**
     * コメント更新: 閲覧認可 → パスのファイルに付いた未削除のコメント（無ければ {@code COMMENT_NOT_FOUND}）→ 作者本人だけ。
     */
    public void authorizeCommentUpdate(Long fileId, Long commentId, Long userId) {
        FileAndFolder target = viewFile(fileId, userId);
        if (target.tournament()) {
            return;
        }
        SharedFileCommentEntity comment = findComment(fileId, commentId);
        if (comment.getUserId() == null || !comment.getUserId().equals(userId)) {
            throw new BusinessException(FileSharingErrorCode.INSUFFICIENT_PERMISSION);
        }
    }

    /**
     * コメント削除: 閲覧認可 → パスのファイルに付いた未削除のコメント → 作者本人か管理者（作者退会は管理者だけ）。
     */
    public void authorizeCommentDelete(Long fileId, Long commentId, Long userId) {
        FileAndFolder target = viewFile(fileId, userId);
        if (target.tournament()) {
            return;
        }
        SharedFileCommentEntity comment = findComment(fileId, commentId);
        boolean author = comment.getUserId() != null && comment.getUserId().equals(userId);
        if (author || folderAccessGuard.canWriteFiles(target.folder(), userId)) {
            return;
        }
        throw new BusinessException(FileSharingErrorCode.INSUFFICIENT_PERMISSION);
    }

    /**
     * ファイル権限の一覧: 対象（FILE / FOLDER）の閲覧認可のうえで管理者だけ（Q5）。
     *
     * @param targetType {@code FILE} か {@code FOLDER}（大小文字を区別。ほかは 400）
     */
    public void authorizePermissionList(String targetType, Long targetId, Long userId) {
        PermissionTarget type = parseTarget(targetType);
        if (type == PermissionTarget.FILE) {
            FileAndFolder target = resolveFile(targetId, FileSharingErrorCode.FILE_NOT_FOUND);
            if (target.tournament()) {
                folderScopeAccessGuard.checkFolderViewByFileId(targetId, userId);
                return;
            }
            requireFileManager(target, userId, FileSharingErrorCode.FILE_NOT_FOUND);
        } else {
            SharedFolderEntity folder = resolveFolder(targetId, FileSharingErrorCode.FOLDER_NOT_FOUND);
            if (SharedFolderAccessGuard.isTournamentScope(folder)) {
                folderScopeAccessGuard.checkFolderViewByFolderId(targetId, userId);
                return;
            }
            requireFolderManager(folder, userId, FileSharingErrorCode.FOLDER_NOT_FOUND);
        }
    }

    /**
     * ファイル権限の付与: 対象の閲覧認可のうえで管理者だけ。大会系は従来どおり投稿認可（存在秘匿つき）。
     */
    public void authorizePermissionCreate(String targetType, Long targetId, Long userId) {
        PermissionTarget type = parseTarget(targetType);
        if (type == PermissionTarget.FILE) {
            FileAndFolder target = resolveFile(targetId, FileSharingErrorCode.FILE_NOT_FOUND);
            if (target.tournament()) {
                folderScopeAccessGuard.requirePostConcealedByFileId(targetId, userId);
                folderScopeAccessGuard.checkFolderPostByFileId(targetId, userId);
                return;
            }
            requireFileManager(target, userId, FileSharingErrorCode.FILE_NOT_FOUND);
        } else {
            SharedFolderEntity folder = resolveFolder(targetId, FileSharingErrorCode.FOLDER_NOT_FOUND);
            if (SharedFolderAccessGuard.isTournamentScope(folder)) {
                folderScopeAccessGuard.requirePostConcealedByFolderId(targetId, userId);
                folderScopeAccessGuard.checkFolderPostByFolderId(targetId, userId);
                return;
            }
            requireFolderManager(folder, userId, FileSharingErrorCode.FOLDER_NOT_FOUND);
        }
    }

    /**
     * ファイル権限の削除: 権限（無ければ {@code PERMISSION_NOT_FOUND}）→ 対象の閲覧認可 → 管理者だけ。
     * 対象を見られない者・対象が解決できない行は、権限の不在と同一の {@code PERMISSION_NOT_FOUND}。
     */
    public void authorizePermissionDelete(Long permissionId, Long userId) {
        FilePermissionEntity permission = permissionRepository.findById(permissionId)
                .orElseThrow(() -> new BusinessException(FileSharingErrorCode.PERMISSION_NOT_FOUND));
        FileSharingErrorCode conceal = FileSharingErrorCode.PERMISSION_NOT_FOUND;
        // 新規入力は大文字だけを受けるが、厳格化より前の API は小文字（file／folder）も保存していた。保存済みの行は大小文字を
        // 区別せずに対象種別を解決してから認可する（CMP-261222-1602 検分 P2。移行 SQL は作らない）
        if (PermissionTarget.FILE.name().equalsIgnoreCase(permission.getTargetType())) {
            FileAndFolder target = resolveFile(permission.getTargetId(), conceal);
            if (target.tournament()) {
                folderScopeAccessGuard.checkFolderPostByFileId(permission.getTargetId(), userId);
                return;
            }
            requireFileManager(target, userId, conceal);
        } else if (PermissionTarget.FOLDER.name().equalsIgnoreCase(permission.getTargetType())) {
            SharedFolderEntity folder = resolveFolder(permission.getTargetId(), conceal);
            if (SharedFolderAccessGuard.isTournamentScope(folder)) {
                folderScopeAccessGuard.checkFolderPostByFolderId(permission.getTargetId(), userId);
                return;
            }
            requireFolderManager(folder, userId, conceal);
        } else {
            // 厳格化（CMP-261222-1602）より前に作られた FILE／FOLDER 以外の対象種別の行は、対象を解決できないため不在と同一に扱う
            throw new BusinessException(conceal);
        }
    }

    // ── 内部 ────────────────────────────────────────────────────────────

    private record FileAndFolder(SharedFileEntity file, SharedFolderEntity folder) {
        boolean tournament() {
            return SharedFolderAccessGuard.isTournamentScope(folder);
        }
    }

    /** ファイル（ゴミ箱を除く）とフォルダを解決し、閲覧認可を当てる。大会系は従来の閲覧認可。 */
    private FileAndFolder viewFile(Long fileId, Long userId) {
        FileAndFolder target = resolveFile(fileId, FileSharingErrorCode.FILE_NOT_FOUND);
        if (target.tournament()) {
            folderScopeAccessGuard.checkFolderViewByFileId(fileId, userId);
        } else {
            folderAccessGuard.authorizeFileViewConcealed(target.folder(), target.file(), userId,
                    FileSharingErrorCode.FILE_NOT_FOUND);
        }
        return target;
    }

    private FileAndFolder resolveFile(Long fileId, FileSharingErrorCode notFound) {
        SharedFileEntity file = fileRepository.findById(fileId)
                .orElseThrow(() -> new BusinessException(notFound));
        // 親フォルダが論理削除済みでもファイル不在と同一の応答にする（存在の区別を作らない）
        SharedFolderEntity folder = folderRepository.findById(file.getFolderId())
                .orElseThrow(() -> new BusinessException(notFound));
        return new FileAndFolder(file, folder);
    }

    private SharedFolderEntity resolveFolder(Long folderId, FileSharingErrorCode notFound) {
        return folderRepository.findById(folderId).orElseThrow(() -> new BusinessException(notFound));
    }

    private void requireFileManager(FileAndFolder target, Long userId, FileSharingErrorCode conceal) {
        folderAccessGuard.authorizeFileViewConcealed(target.folder(), target.file(), userId, conceal);
        folderAccessGuard.authorizeFileWrite(target.folder(), userId, conceal);
    }

    private void requireFolderManager(SharedFolderEntity folder, Long userId, FileSharingErrorCode conceal) {
        folderAccessGuard.authorizeFolderViewConcealed(folder, userId, conceal);
        folderAccessGuard.authorizeFileWrite(folder, userId, conceal);
    }

    private SharedFileCommentEntity findComment(Long fileId, Long commentId) {
        // 論理削除済みは @SQLRestriction で除かれ、不在と同一になる
        return commentRepository.findByIdAndFileId(commentId, fileId)
                .orElseThrow(() -> new BusinessException(FileSharingErrorCode.COMMENT_NOT_FOUND));
    }

    private static PermissionTarget parseTarget(String targetType) {
        return EnumInputParser.parse(PermissionTarget.class, targetType, "targetType");
    }
}
