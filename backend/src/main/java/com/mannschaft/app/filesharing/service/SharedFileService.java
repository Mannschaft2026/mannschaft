package com.mannschaft.app.filesharing.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.storage.PresignedUploadResult;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclDownloadRequest;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAccessService;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.filesharing.FileScopeType;
import com.mannschaft.app.filesharing.FileSharingErrorCode;
import com.mannschaft.app.filesharing.FileSharingMapper;
import com.mannschaft.app.filesharing.FileVisibilityRole;
import com.mannschaft.app.filesharing.dto.CreateFileRequest;
import com.mannschaft.app.filesharing.dto.FileResponse;
import com.mannschaft.app.filesharing.dto.SharedFileDownloadUrlResponse;
import com.mannschaft.app.filesharing.dto.SharedFilePresignRequest;
import com.mannschaft.app.filesharing.dto.SharedFilePresignResponse;
import com.mannschaft.app.filesharing.dto.UpdateFileRequest;
import com.mannschaft.app.filesharing.entity.SharedFileEntity;
import com.mannschaft.app.filesharing.entity.SharedFileVersionEntity;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import com.mannschaft.app.filesharing.repository.SharedFileRepository;
import com.mannschaft.app.filesharing.repository.SharedFileVersionRepository;
import com.mannschaft.app.filesharing.repository.SharedFolderRepository;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 共有ファイルサービス。ファイルのCRUDを担当する。
 *
 * <p>F13 Phase 4-ε で容量に接続した。CMP-261217-0206 から、ファイル登録時は
 * {@link SharedFileQuotaService#recordFileUploadWithinQuota}（契約行のロック後の値で上限を判定して加算）を、
 * 論理削除後は {@link SharedFileQuotaService#recordFileDeletion} を呼ぶ。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class SharedFileService {

    /** F13 Phase 5-a: presigned URL 発行に使用。 */
    private static final Duration PRESIGN_TTL = Duration.ofMinutes(15);

    /** ダウンロード用 Presigned GET URL の有効期限。 */
    private static final Duration PRESIGN_DOWNLOAD_TTL = Duration.ofMinutes(15);

    private final SharedFileRepository fileRepository;
    private final SharedFileVersionRepository versionRepository;
    private final FileSharingMapper fileSharingMapper;
    private final SharedFolderService folderService;
    private final SharedFileQuotaService quotaService;
    /** F13 Phase 5-a: R2 presigned URL 発行に使用。 */
    private final R2StorageService r2StorageService;
    /**
     * ダウンロード URL 発行時のスコープ別閲覧認可に使用。
     * ファイル → フォルダ → スコープの順に解決し、PERSONAL=本人以外404 / TEAM・ORG=中身を見られない者はファイル不在と同一の 404 /
     * 大会=連絡スペース認可を当てる（fileId を渡すだけで他チーム・他人のファイルを落とせないこと）。
     */
    private final SharedFolderQueryService folderQueryService;
    /**
     * F08.7.1 / 04: 大会・ディビジョンスコープのフォルダ／ファイルに対する横断認可ゲート。
     * 大会以外（TEAM/ORG/PERSONAL）のスコープでは no-op（既存挙動を変えない）。
     */
    private final FolderScopeAccessGuard folderScopeAccessGuard;
    private final StorageAclService storageAclService;
    private final StorageAccessService storageAccessService;
    /** CMP-261217-0206 S-6: フォルダ行の共有ロック。 */
    private final SharedFolderRepository folderRepository;
    /** CMP-261217-0206 S-6: ガードが読んだ古いファイルを外してからロック付きで取り直す。 */
    private final EntityManager entityManager;
    /**
     * 書き込み（アップロード URL 発行・作成・名前変更・移動・削除）の認可（CMP-261222-1336）。
     * 判定は {@link SharedFolderAccessGuard#authorizeFileWrite} の 1 か所に置く（既存ファイル起点は、最低可視ロールも見る
     * {@link SharedFolderAccessGuard#authorizeExistingFileWrite}。CMP-261226-1810）。
     */
    private final SharedFolderAccessGuard folderAccessGuard;

    /**
     * ファイルアップロード用の Presigned PUT URL を発行する。
     *
     * <p><b>F13 Phase 5-a</b>: クライアントが fileKey を自前生成する代わりに、
     * サーバー側で新統一パス命名規則 {@code files/{scopeType}/{scopeId}/{uuid}.{ext}}
     * に従った fileKey を生成する。クライアントは返却された {@code uploadUrl} を使って
     * R2 に直接 PUT し、完了後に {@code fileKey} を {@code createFile} API に渡す。</p>
     *
     * @param folderId フォルダ ID（スコープ解決の基準）
     * @param actorId  操作者ユーザー ID
     * @param req      presign リクエスト
     * @return presign レスポンス（uploadUrl / fileKey / expiresInSeconds）
     */
    @Transactional
    public SharedFilePresignResponse presignUpload(Long folderId, Long actorId, SharedFilePresignRequest req) {
        // F08.7.1 / 04 §5: 大会フォルダはアップロード認可（チーム代表＋主催者）を通す。
        folderScopeAccessGuard.checkFolderPostByFolderId(folderId, actorId);
        // 1. フォルダ取得
        SharedFolderEntity folder = folderService.findFolderOrThrow(folderId);
        folderAccessGuard.authorizeFileWrite(folder, actorId, FileSharingErrorCode.FOLDER_NOT_FOUND);

        // 2. クォータ事前チェック
        long fileSize = req.fileSize() != null ? req.fileSize() : 0L;
        quotaService.checkFileQuota(folder, fileSize);

        // 3. スコープ解決（物理パス用 scopeId）
        // F08.7.1 §3.1: 大会/ディビジョンは scope_ref_id（tournament_id / division_id）を物理パスに使い、
        // 大会単位の容量内訳を可視化できるようにする（クォータ計量は §6 で主催組織に集約・別レイヤ）。
        FileScopeType fileScopeType = folder.getScopeType();
        String scopeTypeStr = fileScopeType.name(); // TEAM / ORGANIZATION / PERSONAL / TOURNAMENT(_DIVISION)
        Long scopeId = switch (fileScopeType) {
            case TEAM -> folder.getTeamId();
            case ORGANIZATION -> folder.getOrganizationId();
            case PERSONAL -> folder.getUserId();
            case TOURNAMENT, TOURNAMENT_DIVISION -> folder.getScopeRefId();
        };

        // 4. fileKey 生成: files/{scopeType}/{scopeId}/{uuid}.{ext}
        String ext = resolveExtension(req.contentType());
        String fileKey = "files/" + scopeTypeStr + "/" + scopeId + "/" + UUID.randomUUID() + "." + ext;

        // 5. presigned URL 発行
        PresignedUploadResult result = r2StorageService.generateUploadUrl(
                fileKey, req.contentType(), PRESIGN_TTL);
        storageAclService.registerPending(fileKey, actorId, aclScope(fileScopeType, scopeId, actorId),
                req.contentType(), PRESIGN_TTL,
                new StorageAclContentReference("SHARED_FOLDER", folderId.toString()));

        log.info("ファイル共有 presign-upload 発行: folderId={}, actorId={}, scope={}/{}, fileKey={}",
                folderId, actorId, scopeTypeStr, scopeId, fileKey);

        return new SharedFilePresignResponse(result.uploadUrl(), fileKey, result.expiresInSeconds());
    }

    /**
     * ファイルダウンロード用の Presigned GET URL を発行する。
     *
     * <p><b>根治</b>: FE {@code useFileSharingApi.getDownloadUrl(fileId)} が叩く
     * {@code GET /api/v1/files/{fileId}/download-url} に対応する EP がこれまで存在せず、
     * 非存在ルート → NoResourceFound → catch-all で 500 になっていた。本メソッドで実装する。</p>
     *
     * <p><b>認可（漏洩防止の核）</b>: file → folder を解決し、
     * {@link SharedFolderQueryService#authorizeFolderViewById} でフォルダスコープ別の閲覧認可を当てる。
     * PERSONAL は所有者本人以外 404（存在隠蔽）・TEAM/ORG は中身を見られない者が不在と同一の 404・大会は連絡スペース認可。
     * fileId を渡すだけで他チーム・他人のファイルを落とせないことを保証する。
     * 認可を通過した場合のみ R2 Presigned GET URL を発行する。</p>
     *
     * @param fileId  ファイル ID
     * @param actorId 操作者ユーザー ID（未認証は呼び出し元 Controller で 401 となるため非 null 想定）
     * @return ダウンロード URL レスポンス（downloadUrl / expiresInSeconds）
     */
    public SharedFileDownloadUrlResponse presignDownload(Long fileId, Long actorId) {
        // 1. ファイル取得（存在しなければ FILE_NOT_FOUND → 404）
        SharedFileEntity file = findFileOrThrow(fileId);

        // 2. 認可: file → folder → スコープ別閲覧認可（PERSONAL・TEAM・ORG の見られない者は 404 / 大会 連絡スペース認可）
        //    ＋ B: 最低可視ロール（ファイル値優先→フォルダ継承）＋ C: DL 禁止フラグ（実効=フォルダ OR ファイル）。
        //    認可が通らなければここで例外が飛び、URL は一切発行されない（漏洩防止・DL 抑止）。
        folderQueryService.authorizeDownload(fileId, actorId);

        // 3. 認可済みファイルと現行バージョンから復元した ACL タプルを照合して URL を発行する。
        String downloadUrl = generateDownloadUrl(file);

        log.info("ファイル共有 download-url 発行: fileId={}, actorId={}, fileKey={}",
                fileId, actorId, file.getFileKey());

        return new SharedFileDownloadUrlResponse(downloadUrl, PRESIGN_DOWNLOAD_TTL.toSeconds());
    }

    /**
     * フォルダ内のファイル一覧を取得する。
     *
     * <p><b>IDOR 封鎖</b>: 先頭で {@link SharedFolderQueryService#authorizeFolderViewById}
     * を通し、フォルダスコープ別の閲覧認可を当てる。QueryService へ一本化することで、
     * PERSONAL=本人以外404（存在隠蔽）/ TEAM・ORG=中身を見られない者は不在フォルダと同一の 404 {@code FOLDER_NOT_FOUND}、
     * 最低可視ロール未満の所属者は 403（CMP-261222-1959）/ 大会=連絡スペース認可（guard 委譲）を
     * 全スコープに一貫して適用する。</p>
     *
     * @param folderId フォルダID
     * @param userId   操作ユーザーID（未認証は呼び出し元 Controller で 401 となるため非 null 想定）
     * @return ファイルレスポンスリスト
     */
    public List<FileResponse> listFiles(Long folderId, Long userId) {
        // IDOR 封鎖: フォルダスコープ別の閲覧認可（PERSONAL 本人以外・TEAM・ORG 非メンバーは不在と同一の 404 / 大会 連絡スペース認可）。
        // authorizeFolderViewById は内部で大会スコープを FolderScopeAccessGuard へ委譲するため、大会の従来挙動は不変。
        folderQueryService.authorizeFolderViewById(folderId, userId);
        // B: フォルダより厳しいファイル個別 min role のメタ露出を封鎖する。ユーザーが満たすレベルをクエリ段階で絞る
        //    （NULL ファイルはフォルダ継承で常に可視・全許可時＝SYSTEM_ADMIN/PERSONAL は従来の絞り無しクエリ）。
        Set<FileVisibilityRole> allowedLevels = folderQueryService.resolveVisibleFileLevels(folderId, userId);
        List<SharedFileEntity> files;
        if (allowedLevels == null) {
            files = fileRepository.findByFolderIdOrderByNameAsc(folderId); // 全許可（フィルタ不要）
        } else if (allowedLevels.isEmpty()) {
            files = fileRepository.findByFolderIdAndMinVisibleRoleIsNullOrderByNameAsc(folderId); // NULL のみ可視
        } else {
            files = fileRepository.findVisibleByFolderIdAndLevels(folderId, allowedLevels);
        }
        SharedFolderEntity folder = folderService.findFolderOrThrow(folderId);
        return fileSharingMapper.toFileResponseList(filterFilesWithReadableStorageAcl(files, folder));
    }

    /**
     * フォルダ内のファイル一覧をページングで取得する。
     *
     * <p><b>IDOR 封鎖（情報漏洩根治）</b>: {@link #listFiles} と同じくフォルダスコープ別の閲覧認可を
     * 先頭で通す（folderId を渡すだけで他チーム・他人のファイルメタを列挙できないことを保証する）。</p>
     *
     * @param folderId フォルダID
     * @param userId   操作ユーザーID
     * @param pageable ページング情報
     * @return ファイルレスポンスのページ
     */
    public Page<FileResponse> listFilesPaged(Long folderId, Long userId, Pageable pageable) {
        // IDOR 封鎖: フォルダスコープ別の閲覧認可（PERSONAL 本人以外・TEAM・ORG 非メンバーは不在と同一の 404 / 大会 連絡スペース認可）。
        folderQueryService.authorizeFolderViewById(folderId, userId);
        // B: ファイル個別 min role の絞り込みをクエリ段階で行い、ページング総件数・総ページ数を整合させる
        //    （取得後 Java フィルタだと Page の件数がズレるため必ず SQL 段階で絞る）。
        Set<FileVisibilityRole> allowedLevels = folderQueryService.resolveVisibleFileLevels(folderId, userId);
        Page<SharedFileEntity> page;
        if (allowedLevels == null) {
            page = fileRepository.findByFolderIdOrderByNameAsc(folderId, pageable); // 全許可（フィルタ不要）
        } else if (allowedLevels.isEmpty()) {
            page = fileRepository.findByFolderIdAndMinVisibleRoleIsNullOrderByNameAsc(folderId, pageable); // NULL のみ可視
        } else {
            page = fileRepository.findVisibleByFolderIdAndLevels(folderId, allowedLevels, pageable);
        }
        if (page.isEmpty()) {
            return page.map(fileSharingMapper::toFileResponse);
        }
        SharedFolderEntity folder = folderService.findFolderOrThrow(folderId);
        List<FileResponse> content = filterFilesWithReadableStorageAcl(page.getContent(), folder).stream()
                .map(fileSharingMapper::toFileResponse)
                .toList();
        return new PageImpl<>(content, pageable, page.getTotalElements());
    }

    /**
     * ファイル詳細を取得する。
     *
     * <p><b>IDOR 封鎖（情報漏洩根治）</b>: まず {@link #findFileOrThrow} でファイル実在を確認（不在は 404）し、
     * 次に解決した folderId で {@link SharedFolderQueryService#authorizeFolderViewById} を通す。順序は
     * 「fileId 実在確認（404）→ フォルダ認可（TEAM/ORG 非メンバー・他人 PERSONAL は不在と同一の 404）」を保ち、存在秘匿の
     * 一貫性を担保する。</p>
     *
     * @param fileId ファイルID
     * @param userId 操作ユーザーID
     * @return ファイルレスポンス
     */
    public FileResponse getFile(Long fileId, Long userId) {
        // 1. fileId 実在確認（不在は FILE_NOT_FOUND → 404）。
        SharedFileEntity entity = findFileOrThrow(fileId);
        // 2. file → folder を解決し、フォルダスコープ別の閲覧認可＋B: 最低可視ロール（ファイル値優先→フォルダ継承）を当てる（IDOR 封鎖）。
        folderQueryService.authorizeFileViewById(fileId, userId);
        return fileSharingMapper.toFileResponse(entity);
    }

    /**
     * 共有リンク経由でファイル詳細を取得する（フォルダスコープ認可を <b>通さない</b>内部用）。
     *
     * <p>共有リンクはトークン自体が capability（所持と任意のパスワードで閲覧可）であり、
     * 正当に発行されたリンクからの取得はフォルダスコープ認可の対象外とする。
     * {@link SharedFileLinkService#accessLink} からのみ呼ぶこと。</p>
     *
     * @param fileId ファイル ID
     * @return ファイルレスポンス
     */
    public FileResponse getFileForSharedLink(Long fileId) {
        SharedFileEntity entity = findFileOrThrow(fileId);
        resolveDownloadRequest(entity);
        return fileSharingMapper.toFileResponse(entity);
    }

    /**
     * PR-D: 公開リンク経由の DL URL を発行する（フォルダスコープ認可を <b>通さない</b>）。
     *
     * <p>公開リンクはトークンが capability のため membership / role 認可は当てないが、
     * <b>C: DL 禁止フラグ（download_disabled・実効 = フォルダ OR ファイル）は必ず貫通防御</b>する
     * （{@link SharedFolderQueryService#checkDownloadDisabledForSharedLink}）。呼び出し側
     * {@link SharedFileLinkService#presignDownloadForLink} が事前にリンクの download_allowed（B'）を
     * 確認済みであること（download_allowed かつ NOT download_disabled の AND）を前提とする。</p>
     *
     * @param fileId ファイル ID
     * @return ダウンロード URL レスポンス（downloadUrl / expiresInSeconds）
     */
    public SharedFileDownloadUrlResponse presignDownloadForSharedLink(Long fileId) {
        SharedFileEntity file = findFileOrThrow(fileId);
        // C: DL 禁止フラグ（フォルダ OR ファイル）。公開リンクでも C は貫通防御（C 優先の AND 評価）。
        folderQueryService.checkDownloadDisabledForSharedLink(fileId);
        String downloadUrl = generateDownloadUrl(file);
        log.info("ファイル共有 公開リンク download-url 発行: fileId={}, fileKey={}", fileId, file.getFileKey());
        return new SharedFileDownloadUrlResponse(downloadUrl, PRESIGN_DOWNLOAD_TTL.toSeconds());
    }

    /**
     * ファイルを作成する。
     *
     * <p>CMP-261217-0206 S-6（A7）: フォルダ行を共有ロック（FOR SHARE）で取り直して削除状態を確かめ、ファイル・版の
     * INSERT → ACL claim → {@link SharedFileQuotaService#recordFileUploadWithinQuota}（契約行のロック後の値で上限を判定
     * して加算）の順で進める。目安の {@code checkFileQuota} は呼ばない（AC-23u）。ロック順序は「親コンテンツ行 → 契約行」で、
     * フォルダ削除（B7: フォルダ行の排他ロックが先）と循環しない（AC-37a）。</p>
     *
     * @param userId  作成者ユーザーID
     * @param request 作成リクエスト
     * @return 作成されたファイルレスポンス
     */
    @Transactional
    public FileResponse createFile(Long userId, CreateFileRequest request) {
        // F08.7.1 / 04 §5: 大会フォルダはアップロード認可を通す。
        folderScopeAccessGuard.checkFolderPostByFolderId(request.getFolderId(), userId);
        // CMP-261217-0206 S-6: フォルダ行を共有ロックで取り直す（削除済みなら FOLDER_NOT_FOUND で何も計上しない）
        SharedFolderEntity folder = lockFolderForShare(request.getFolderId());
        folderAccessGuard.authorizeFileWrite(folder, userId, FileSharingErrorCode.FOLDER_NOT_FOUND);
        long fileSize = request.getFileSize() != null ? request.getFileSize() : 0L;

        SharedFileEntity entity = SharedFileEntity.builder()
                .folderId(request.getFolderId())
                .name(request.getName())
                .fileKey(request.getFileKey())
                .fileSize(request.getFileSize())
                .contentType(request.getContentType())
                .description(request.getDescription())
                // B/C: ファイル個別の最低可視ロール・DL 禁止フラグ（未指定は NULL / false = 従来挙動）。
                .minVisibleRole(request.getMinVisibleRole())
                .downloadDisabled(Boolean.TRUE.equals(request.getDownloadDisabled()))
                .createdBy(userId)
                .build();

        SharedFileEntity saved = fileRepository.save(entity);
        SharedFileVersionEntity version = SharedFileVersionEntity.builder()
                .fileId(saved.getId())
                .versionNumber(1)
                .fileKey(request.getFileKey())
                .fileSize(request.getFileSize())
                .contentType(request.getContentType())
                .uploadedBy(userId)
                .comment("初回アップロード")
                .build();
        SharedFileVersionEntity savedVersion = versionRepository.save(version);
        StorageAclScope aclScope = aclScope(folder.getScopeType(), scopeIdOf(folder), userId);
        storageAclService.claimPending(request.getFileKey(), userId, aclScope,
                new StorageAclContentReference("SHARED_FOLDER", folder.getId().toString()),
                new StorageAclAttachmentBinding("SHARED_FILE_VERSION", savedVersion.getId().toString()));

        // CMP-261217-0206: 契約行のロック後の値で上限を判定して加算する（超過は FILE_SHARING_016 で取引ごと巻き戻る）
        quotaService.recordFileUploadWithinQuota(quotaService.resolveScope(folder), saved.getId(), fileSize, userId);

        log.info("ファイル作成: fileId={}, folderId={}", saved.getId(), request.getFolderId());
        return fileSharingMapper.toFileResponse(saved);
    }

    /**
     * CMP-261217-0206 S-6: フォルダ行を共有ロック（FOR SHARE）で取り直す。論理削除済み・不在なら {@code FOLDER_NOT_FOUND}。
     *
     * <p>ロックを掛けた読み取りなので、待機中にコミットされたフォルダ削除（B7）も見える。</p>
     */
    SharedFolderEntity lockFolderForShare(Long folderId) {
        return folderRepository.findByIdForShare(folderId)
                .orElseThrow(() -> new BusinessException(FileSharingErrorCode.FOLDER_NOT_FOUND));
    }

    /**
     * CMP-261217-0206 S-6: ファイル行を排他ロック（FOR UPDATE）で取り直す。論理削除済み・不在なら {@code FILE_NOT_FOUND}。
     *
     * <p>認可のガードが先に読み込んだ古いインスタンス（{@code found}）は永続化コンテキストから外してから取り直す。
     * 管理中のままロック付きの問い合わせをすると、待機中にコミットされた版の追加で {@code @Version} が進んでいた場合に
     * Hibernate が古い状態との食い違いを {@code StaleObjectStateException} にするため（実 DB の AC-37b で確認）。
     * 外してから取り直すと、ロックを掛けた読み取りの最新の行（版番号・サイズ・{@code @Version}）が新しく管理される。</p>
     */
    SharedFileEntity lockFileForUpdate(Long fileId, SharedFileEntity found) {
        entityManager.detach(found);
        return fileRepository.findByIdForUpdate(fileId)
                .orElseThrow(() -> new BusinessException(FileSharingErrorCode.FILE_NOT_FOUND));
    }

    /**
     * CMP-261217-0206 AC-47: ロック後に読み直したファイルが、先にロックしたフォルダにまだ属しているかを確かめる。
     *
     * <p>最初の読み取りからファイル行のロックまでの間にフォルダの移動（{@link #updateFile}）がコミットされると、読み直した
     * ファイルは移動先にあるのに、認可・ACL の登録・容量の計上には移動元のフォルダが使われてしまう。不一致なら中止し、
     * 楽観ロックの競合と同じ 409 {@code COMMON_003}（「他のユーザーがデータを更新しました。最新の内容を確認して再度お試しください」）
     * を返す。detach と取り直しを入れる前は、この競合は {@code @Version} の食い違いで同じ 409 になっていたので、応答の契約を
     * 変えない。</p>
     *
     * <p>呼び出し元は、ロックした移動元のフォルダで書き込みの認可を<b>先に</b>行ってから呼ぶこと。移動元を閲覧できない人に
     * 409 を返すと、ファイルの存在が分かってしまう（存在秘匿。AC-47c/d）。</p>
     */
    static void requireStillInFolder(SharedFileEntity locked, SharedFolderEntity lockedFolder) {
        if (!Objects.equals(locked.getFolderId(), lockedFolder.getId())) {
            throw new BusinessException(CommonErrorCode.COMMON_003);
        }
    }

    static StorageAclScope aclScope(FileScopeType type, Long scopeId, Long ownerId) {
        return switch (type) {
            case TEAM -> StorageAclScope.team(scopeId);
            case ORGANIZATION -> StorageAclScope.organization(scopeId);
            case PERSONAL -> StorageAclScope.personal(ownerId);
            case TOURNAMENT -> StorageAclScope.tournament(scopeId);
            case TOURNAMENT_DIVISION -> StorageAclScope.tournamentDivision(scopeId);
        };
    }

    static Long scopeIdOf(SharedFolderEntity folder) {
        return switch (folder.getScopeType()) {
            case TEAM -> folder.getTeamId();
            case ORGANIZATION -> folder.getOrganizationId();
            case PERSONAL -> folder.getUserId();
            case TOURNAMENT, TOURNAMENT_DIVISION -> folder.getScopeRefId();
        };
    }

    private String generateDownloadUrl(SharedFileEntity file) {
        StorageAclDownloadRequest request = resolveDownloadRequest(file);
        return storageAccessService.generateDownloadUrl(
                request.fileKey(), request.scope(), request.parentContentReference(),
                request.attachmentBinding(), PRESIGN_DOWNLOAD_TTL);
    }

    private List<SharedFileEntity> filterFilesWithReadableStorageAcl(
            List<SharedFileEntity> files, SharedFolderEntity folder) {
        if (files.isEmpty()) {
            return files;
        }
        List<StorageAclDownloadRequest> requests = files.stream()
                .map(file -> resolveDownloadRequest(file, folder))
                .flatMap(Optional::stream)
                .toList();
        Map<String, String> downloadUrls = storageAccessService.generateDownloadUrlsForList(
                requests, PRESIGN_DOWNLOAD_TTL);
        return files.stream()
                .filter(file -> downloadUrls.containsKey(file.getFileKey()))
                .toList();
    }

    private StorageAclDownloadRequest resolveDownloadRequest(SharedFileEntity file) {
        SharedFolderEntity folder = folderService.findFolderOrThrow(file.getFolderId());
        return resolveDownloadRequest(file, folder)
                .orElseThrow(() -> new BusinessException(FileSharingErrorCode.FILE_NOT_FOUND));
    }

    private Optional<StorageAclDownloadRequest> resolveDownloadRequest(
            SharedFileEntity file, SharedFolderEntity folder) {
        if (!Objects.equals(file.getFolderId(), folder.getId())) {
            return Optional.empty();
        }
        return versionRepository.findByFileIdAndVersionNumber(file.getId(), file.getCurrentVersion())
                .filter(version -> Objects.equals(file.getFileKey(), version.getFileKey()))
                .map(version -> new StorageAclDownloadRequest(
                        file.getFileKey(),
                        aclScope(folder.getScopeType(), scopeIdOf(folder), folder.getUserId()),
                        new StorageAclContentReference("SHARED_FOLDER", folder.getId().toString()),
                        new StorageAclAttachmentBinding("SHARED_FILE_VERSION", version.getId().toString())));
    }

    /**
     * ファイルを更新する。
     *
     * @param fileId  ファイルID
     * @param request 更新リクエスト
     * @return 更新されたファイルレスポンス
     */
    @Transactional
    public FileResponse updateFile(Long fileId, UpdateFileRequest request) {
        // F08.7.1 / 04 §5: 大会フォルダ配下のファイル更新は編集認可を通す。
        Long actorId = SecurityUtils.getCurrentUserIdOrNull();
        folderScopeAccessGuard.checkFolderPostByFileId(fileId, actorId);
        // 別フォルダへ移動する場合は移動先フォルダの投稿認可も通す（大会フォルダへの持ち込み防止）。
        if (request.getFolderId() != null) {
            folderScopeAccessGuard.checkFolderPostByFolderId(request.getFolderId(), actorId);
        }
        SharedFileEntity entity = findFileOrThrow(fileId);
        SharedFolderEntity sourceFolder = folderService.findFolderOrThrow(entity.getFolderId());
        folderAccessGuard.authorizeExistingFileWrite(sourceFolder, entity, actorId);
        if (request.getFolderId() != null && !request.getFolderId().equals(entity.getFolderId())) {
            SharedFolderEntity targetFolder = folderService.findFolderOrThrow(request.getFolderId());
            folderAccessGuard.authorizeFileWrite(targetFolder, actorId, FileSharingErrorCode.FOLDER_NOT_FOUND);
        }
        if (request.getName() != null) {
            entity.changeName(request.getName());
        }
        if (request.getDescription() != null) {
            entity.changeDescription(request.getDescription());
        }
        if (request.getFolderId() != null) {
            entity.moveToFolder(request.getFolderId());
        }
        // B/C: 指定時のみ更新（PATCH 意味論。未指定は現状維持）。
        if (request.getMinVisibleRole() != null) {
            entity.changeMinVisibleRole(request.getMinVisibleRole());
        }
        if (request.getDownloadDisabled() != null) {
            entity.changeDownloadDisabled(request.getDownloadDisabled());
        }

        SharedFileEntity saved = fileRepository.save(entity);
        log.info("ファイル更新: fileId={}", fileId);
        return fileSharingMapper.toFileResponse(saved);
    }

    /**
     * ファイルを論理削除する。
     *
     * <p>F13 Phase 4-ε: 論理削除後に {@link SharedFileQuotaService#recordFileDeletion} で
     * 使用量を減算する。削除者ユーザーIDは呼び出し元が保持するため、ここでは SecurityUtils
     * から取得する（SharedFileController と同じ方法）。</p>
     *
     * @param fileId  ファイルID
     * @param actorId 操作者ユーザーID
     */
    @Transactional
    public void deleteFile(Long fileId, Long actorId) {
        // F08.7.1 / 04 §5: 大会フォルダ配下のファイル削除は編集認可を通す。
        folderScopeAccessGuard.checkFolderPostByFileId(fileId, actorId);
        SharedFileEntity found = findFileOrThrow(fileId);

        // CMP-261217-0206 S-6（B6）: フォルダ行 FOR SHARE → ファイル行 FOR UPDATE（削除状態を確かめ直す）→ 論理削除 → 減算
        SharedFolderEntity folder = lockFolderForShare(found.getFolderId());
        SharedFileEntity entity = lockFileForUpdate(fileId, found);
        // 認可を移動の照合より先に行う（移動元を閲覧できない人には、移動と競合しても存在しない ID と同じ 404 を返す。AC-47d）
        folderAccessGuard.authorizeExistingFileWrite(folder, entity, actorId);
        requireStillInFolder(entity, folder);
        long fileSize = entity.getFileSize() != null ? entity.getFileSize() : 0L;

        releaseAllVersions(entity);
        entity.softDelete();
        fileRepository.save(entity);

        // F13 Phase 4-ε: 使用量減算
        quotaService.recordFileDeletion(folder, fileId, fileSize, actorId);

        log.info("ファイル削除: fileId={}", fileId);
    }

    /**
     * ファイルを取得する。存在しない場合は例外をスローする。
     */
    public SharedFileEntity findFileOrThrow(Long fileId) {
        return fileRepository.findById(fileId)
                .orElseThrow(() -> new BusinessException(FileSharingErrorCode.FILE_NOT_FOUND));
    }

    private void releaseAllVersions(SharedFileEntity file) {
        // CMP-261217-0206 AC-48: ロック待ちの間にコミットされた版も含めて解放する（ロックを掛けた読み取りで最新を取る）
        versionRepository.findByFileIdForShareOrderByVersionNumberDesc(file.getId()).forEach(version ->
                storageAclService.releaseClaimed(version.getFileKey(),
                        new StorageAclAttachmentBinding("SHARED_FILE_VERSION", version.getId().toString())));
    }

    /**
     * Content-Type から拡張子を解決する。
     *
     * @param contentType MIME タイプ
     * @return 拡張子（ドットなし）
     */
    private String resolveExtension(String contentType) {
        if (contentType == null) return "bin";
        return switch (contentType) {
            case "image/jpeg" -> "jpg";
            case "image/png" -> "png";
            case "image/webp" -> "webp";
            case "image/gif" -> "gif";
            case "image/heic" -> "heic";
            case "application/pdf" -> "pdf";
            case "video/mp4" -> "mp4";
            case "video/webm" -> "webm";
            case "video/quicktime" -> "mov";
            case "application/zip" -> "zip";
            case "application/x-tar" -> "tar";
            case "application/gzip" -> "gz";
            case "text/plain" -> "txt";
            case "text/csv" -> "csv";
            case "application/vnd.ms-excel" -> "xls";
            case "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> "xlsx";
            case "application/msword" -> "doc";
            case "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx";
            default -> "bin";
        };
    }
}
