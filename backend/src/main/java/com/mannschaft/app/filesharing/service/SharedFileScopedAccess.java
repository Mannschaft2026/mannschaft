package com.mannschaft.app.filesharing.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.filesharing.FileScopeType;
import com.mannschaft.app.filesharing.FileSharingErrorCode;
import com.mannschaft.app.filesharing.FileVisibilityRole;
import com.mannschaft.app.filesharing.dto.ScopedSharedFileView;
import com.mannschaft.app.filesharing.dto.SharedFileDownloadUrlResponse;
import com.mannschaft.app.filesharing.entity.SharedFileEntity;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import com.mannschaft.app.filesharing.repository.SharedFileRepository;
import com.mannschaft.app.filesharing.repository.SharedFolderRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 他ドメイン（活動記録の添付など）が、<b>自分のスコープに属するファイルだけ</b>をファイル共有の ACL つきで参照する入口
 * （CMP-261201-2347 陣 A4-5 T7）。
 *
 * <p>判定は「ファイルの所属フォルダのスコープ（種別＋ID）が呼び出し側のスコープと一致する」AND
 * 「ファイル共有の閲覧認可（スコープ在籍・親チーム上限・実効最低可視ロール）」。スコープ種別を必ず照合するので、
 * TEAM と ORGANIZATION で数値 ID が衝突しても、本人の PERSONAL フォルダでも、別スコープのファイルは見えない。
 * 両方のスコープに所属する利用者でも同じ（ファイル側の ACL だけでは排除できない組み合わせ）。</p>
 *
 * <p>汎用のファイル共有 API（{@code /api/v1/files/*}）を開けずに、呼び出し側ドメインの範囲内の口から
 * 添付だけを見せるための部品である。{@code @Transactional} を持たない（他ドメインの tx 入口から呼ばれても、
 * 在籍照会への到達が越境違反 D-3T の新規キーにならないよう、{@link SharedFileReadAuthorizer} と同じ形にする）。
 * Entity は公開しない（D-1）。</p>
 */
@Component
@RequiredArgsConstructor
public class SharedFileScopedAccess {

    /** 1 回に照合できる件数の上限（活動記録の添付上限と同じ。呼び出し側の上限を超えた入力は誤りとして拒否する）。 */
    public static final int MAX_FILES = 10;

    private final SharedFileRepository fileRepository;
    private final SharedFolderRepository folderRepository;
    private final SharedFolderAccessGuard folderAccessGuard;
    private final SharedFileService sharedFileService;

    /**
     * スコープ照合つきでファイルのメタを一括で返す（入力の順）。
     *
     * <p>SQL はファイル 1 回・フォルダ 1 回に、在籍の判定 1 回と、実効最低可視ロールの種類ごとの判定（最大 3 種類）を足した数で、
     * 件数に比例しない（同じスコープのファイルだけが候補になるため、在籍の判定は 1 回で足りる）。</p>
     *
     * @param scopeType 呼び出し側のスコープ種別（{@code TEAM} / {@code ORGANIZATION}。それ以外は全件スコープ外）
     * @param scopeId   呼び出し側のスコープ ID
     * @param fileIds   ファイル ID（重複なし・{@value #MAX_FILES} 件まで）
     * @param userId    閲覧者
     * @return 入力と同じ順の閲覧結果
     */
    public List<ScopedSharedFileView> viewInScope(String scopeType, Long scopeId, List<Long> fileIds, Long userId) {
        FileScopeType type = parseScope(scopeType);
        Objects.requireNonNull(scopeId, "scopeId");
        if (fileIds.size() > MAX_FILES || new LinkedHashSet<>(fileIds).size() != fileIds.size()) {
            throw new IllegalArgumentException("ファイル ID は重複なしで " + MAX_FILES + " 件まで: " + fileIds.size());
        }
        if (fileIds.isEmpty()) {
            return List.of();
        }
        Map<Long, SharedFileEntity> files = fileRepository.findAllById(fileIds).stream()
                .collect(Collectors.toMap(SharedFileEntity::getId, Function.identity()));
        Set<Long> folderIds = files.values().stream().map(SharedFileEntity::getFolderId).collect(Collectors.toSet());
        Map<Long, SharedFolderEntity> folders = folderIds.isEmpty() ? Map.of()
                : folderRepository.findAllById(folderIds).stream()
                        .collect(Collectors.toMap(SharedFolderEntity::getId, Function.identity()));

        List<SharedFolderEntity> inScopeFolders = folders.values().stream()
                .filter(folder -> inScope(folder, type, scopeId)).toList();
        // 候補のフォルダはすべて同じスコープなので、スコープ在籍（親チーム上限つき）の判定は 1 回で足りる。
        boolean baseVisible = !inScopeFolders.isEmpty()
                && folderAccessGuard.canViewTeamOrOrganizationBase(inScopeFolders.get(0), userId);
        Map<FileVisibilityRole, Boolean> roleDecisions = new EnumMap<>(FileVisibilityRole.class);

        List<ScopedSharedFileView> result = new ArrayList<>(fileIds.size());
        for (Long fileId : fileIds) {
            SharedFileEntity file = files.get(fileId);
            SharedFolderEntity folder = file == null ? null : folders.get(file.getFolderId());
            if (file == null || folder == null || !inScope(folder, type, scopeId) || !baseVisible) {
                result.add(ScopedSharedFileView.unavailable(fileId));
                continue;
            }
            FileVisibilityRole role = folderAccessGuard.effectiveMinRole(file, folder);
            // 最低可視ロールの判定は同じスコープ内ではロールの種類だけで決まる（ファイルごとに照会しない）。
            boolean roleOk = role == null || roleDecisions.computeIfAbsent(role,
                    r -> folderAccessGuard.satisfiesMinVisibleRole(folder, r, userId));
            if (!roleOk) {
                result.add(ScopedSharedFileView.unavailable(fileId));
                continue;
            }
            result.add(new ScopedSharedFileView(fileId, true, file.getName(),
                    folderAccessGuard.isDownloadDisabled(folder, file)));
        }
        return result;
    }

    /**
     * スコープ照合つきで DL 用の署名 URL を発行する。
     *
     * <p>ファイル不在・所属フォルダ不在・別スコープは、いずれも不在と同じ {@code FILE_NOT_FOUND}（404）にし、
     * 別スコープのファイルの存在を漏らさない。照合を通ったときだけ {@link SharedFileService#presignDownload} を呼び、
     * ファイル共有の ACL（閲覧認可・最低可視ロール・DL 禁止・保存 ACL）をそのまま重ねる（AND）。</p>
     */
    public SharedFileDownloadUrlResponse presignDownloadInScope(String scopeType, Long scopeId, Long fileId, Long userId) {
        FileScopeType type = parseScope(scopeType);
        SharedFileEntity file = fileRepository.findById(fileId)
                .orElseThrow(() -> new BusinessException(FileSharingErrorCode.FILE_NOT_FOUND));
        SharedFolderEntity folder = folderRepository.findById(file.getFolderId())
                .orElseThrow(() -> new BusinessException(FileSharingErrorCode.FILE_NOT_FOUND));
        if (!inScope(folder, type, scopeId)) {
            throw new BusinessException(FileSharingErrorCode.FILE_NOT_FOUND);
        }
        return sharedFileService.presignDownload(fileId, userId);
    }

    /**
     * 呼び出し側のスコープ種別を、照合に使うファイル共有のスコープ種別に読み替える。
     * TEAM / ORGANIZATION 以外（例: 活動記録の COMMITTEE）は共有フォルダを持たないため {@code null} を返し、
     * 照合では「どのフォルダもスコープ内でない」として扱う（一覧は全件不可、DL は {@code FILE_NOT_FOUND}）。
     */
    private static FileScopeType parseScope(String scopeType) {
        return switch (scopeType) {
            case "TEAM" -> FileScopeType.TEAM;
            case "ORGANIZATION" -> FileScopeType.ORGANIZATION;
            default -> null;
        };
    }

    /** フォルダのスコープ種別と ID が一致するか（種別を必ず照合する。数値 ID の衝突で取り違えない）。 */
    private static boolean inScope(SharedFolderEntity folder, FileScopeType type, Long scopeId) {
        if (type == null || folder.getScopeType() != type) {
            return false;
        }
        Long actual = type == FileScopeType.TEAM ? folder.getTeamId() : folder.getOrganizationId();
        return Objects.equals(actual, scopeId);
    }
}
