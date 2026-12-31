package com.mannschaft.app.gallery.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.common.DomainEventPublisher;
import com.mannschaft.app.common.storage.S3ObjectDeleteEvent;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.StorageErrorCode;
import com.mannschaft.app.common.storage.acl.StorageAccessService;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclDownloadRequest;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.common.storage.quota.StorageFeatureType;
import com.mannschaft.app.common.storage.quota.StorageQuotaService;
import com.mannschaft.app.common.storage.quota.StorageScopeType;
import com.mannschaft.app.gallery.GalleryErrorCode;
import com.mannschaft.app.gallery.GalleryMapper;
import com.mannschaft.app.gallery.GalleryMediaType;
import com.mannschaft.app.gallery.GalleryProcessingStatus;
import com.mannschaft.app.gallery.dto.DownloadResponse;
import com.mannschaft.app.gallery.dto.PhotoResponse;
import com.mannschaft.app.gallery.dto.UpdatePhotoRequest;
import com.mannschaft.app.gallery.dto.UploadPhotosRequest;
import com.mannschaft.app.gallery.dto.UploadPhotosResponse;
import com.mannschaft.app.gallery.entity.PhotoAlbumEntity;
import com.mannschaft.app.gallery.entity.PhotoEntity;
import com.mannschaft.app.gallery.event.PhotoUploadEvent;
import com.mannschaft.app.gallery.repository.PhotoAlbumRepository;
import com.mannschaft.app.gallery.repository.PhotoRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 写真・動画サービス。メディアのアップロード・削除・更新・ダウンロードを担当する。
 *
 * <p><b>F13 Phase 4-δ</b>: アップロード確定（{@link #uploadPhotos}）・削除（{@link #deletePhoto}）時に
 * {@link StorageQuotaService} で使用量を加減算する。スコープはアルバムの teamId / organizationId で決定する。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class PhotoService {

    private final PhotoRepository photoRepository;
    private final PhotoAlbumRepository albumRepository;
    private final PhotoAlbumService albumService;
    private final GalleryMapper galleryMapper;
    private final R2StorageService r2StorageService;
    private final DomainEventPublisher eventPublisher;
    /** F13 Phase 4-δ: 統合ストレージクォータサービス。 */
    private final StorageQuotaService storageQuotaService;
    /** 認可根治戦役 Wave3-B5: 書込CRUD/DL の scope 認可用。 */
    private final AccessControlService accessControlService;
    /** チーム公開範囲の閲覧上限（CMP-261124-0159・F00 §20.3）。読み取りは門、書き込みは書き込み用の別名で書き分ける。 */
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final GalleryStorageAcl galleryStorageAcl;
    private final StorageAclService storageAclService;
    private final StorageAccessService storageAccessService;

    private static final long MAX_FILE_SIZE = 100L * 1024 * 1024; // 100MB（動画対応）
    private static final int MAX_BATCH_SIZE = 20;
    private static final int MAX_PHOTO_COUNT = 5000;

    /** F13 Phase 4-δ: storage_usage_logs.reference_type に記録するテーブル名。 */
    private static final String REFERENCE_TYPE = "photos";

    /**
     * アルバム内メディアをページング取得する。
     *
     * <p>アルバムの公開範囲（見られなければ 404）の後に、entity 由来 scope の閲覧の門（在籍と親チーム上限。403）で
     * 保護する（{@link #getAlbumDownloadUrl}/{@link #getPhotoDownloadUrl} と同じ順）。</p>
     */
    public Page<PhotoResponse> listPhotos(Long albumId, String sort, Pageable pageable, Long userId) {
        PhotoAlbumEntity album =
                albumService.findViewableAlbum(albumId, userId, GalleryErrorCode.ALBUM_NOT_FOUND);
        scopeContentAccessGate.checkScopeContentAccess(userId,
                PhotoAlbumService.resolveScopeId(album.getTeamId(), album.getOrganizationId()),
                PhotoAlbumService.resolveScopeType(album.getTeamId()));

        Page<PhotoEntity> page;
        if ("taken_at".equals(sort)) {
            page = photoRepository.findByAlbumIdOrderByTakenAtDesc(albumId, pageable);
        } else {
            page = photoRepository.findByAlbumIdOrderBySortOrder(albumId, pageable);
        }
        return page.map(galleryMapper::toPhotoResponse);
    }

    /**
     * メディアをアップロードする（メタデータ登録）。
     *
     * <p>受け付けるキーは、登録者本人がこのアルバム・この用途向けに発行したものだけ。写真の行を作って
     * 台帳をその写真へ束縛し、そのあとで実体の存在を確認する（先に束縛するので、使えないキーの実体の有無は
     * 答えない）。1件でも不正なら全件が巻き戻る。</p>
     *
     * <p><b>F13 Phase 4-δ</b>: DB INSERT 完了後に {@link StorageQuotaService#recordUpload} で
     * 使用量を加算する。スコープはアルバムの teamId / organizationId で決定する。</p>
     */
    @Transactional
    public UploadPhotosResponse uploadPhotos(Long albumId, Long userId, UploadPhotosRequest request) {
        if (request.getPhotos().size() > MAX_BATCH_SIZE) {
            throw new BusinessException(GalleryErrorCode.BATCH_UPLOAD_LIMIT_EXCEEDED);
        }

        // 最初にアルバムの行をロックし、同じアルバムの登録・削除・編集と直列にする（ロックの順はアルバム → 台帳 → 容量）。
        PhotoAlbumEntity album =
                albumService.lockViewableAlbum(albumId, userId, GalleryErrorCode.ALBUM_NOT_FOUND);

        // 認可根治戦役 Wave3-B5: メンバーであること、かつ ADMIN/DEPUTY_ADMIN またはアルバムが
        // allowMemberUpload=true であることを要求する（entity が保持する業務フラグを実効化）。
        Long authzScopeId = PhotoAlbumService.resolveScopeId(album.getTeamId(), album.getOrganizationId());
        String authzScopeType = PhotoAlbumService.resolveScopeType(album.getTeamId());
        scopeContentAccessGate.checkMembershipForWrite(userId, authzScopeId, authzScopeType);
        boolean canUpload = accessControlService.isAdminOrAbove(userId, authzScopeId, authzScopeType)
                || Boolean.TRUE.equals(album.getAllowMemberUpload());
        if (!canUpload) {
            throw new BusinessException(GalleryErrorCode.UPLOAD_NOT_ALLOWED);
        }

        // ファイルサイズ・種別チェック（保存を始める前に全件を確かめる）
        for (UploadPhotosRequest.PhotoItem item : request.getPhotos()) {
            if (item.getFileSize() > MAX_FILE_SIZE) {
                throw new BusinessException(GalleryErrorCode.FILE_SIZE_EXCEEDED);
            }
            if (resolveMediaType(item) == GalleryMediaType.PHOTO && thumbnailKeyOf(item) != null) {
                // 写真のサムネイルはサーバーが生成する。クライアント指定は動画だけ。
                throw new BusinessException(CommonErrorCode.COMMON_001);
            }
        }

        // 写真枚数上限チェック（既存の内部クォータ）
        int currentPhotoCount;
        if (album.getTeamId() != null) {
            currentPhotoCount = albumRepository.sumPhotoCountByTeamId(album.getTeamId());
        } else {
            currentPhotoCount = albumRepository.sumPhotoCountByOrganizationId(album.getOrganizationId());
        }

        if (currentPhotoCount + request.getPhotos().size() > MAX_PHOTO_COUNT) {
            throw new BusinessException(GalleryErrorCode.PHOTO_LIMIT_EXCEEDED);
        }

        // F13 Phase 4-δ: スコープ解決
        StorageScopeType scopeType = album.getTeamId() != null
                ? StorageScopeType.TEAM : StorageScopeType.ORGANIZATION;
        Long scopeId = album.getTeamId() != null ? album.getTeamId() : album.getOrganizationId();

        StorageAclScope aclScope = galleryStorageAcl.scope(album);
        StorageAclContentReference thumbnailParent =
                galleryStorageAcl.parent(album, GalleryStorageAcl.Usage.THUMBNAIL);

        List<UploadPhotosResponse.UploadedPhotoInfo> uploadedPhotos = new ArrayList<>();
        List<Long> savedPhotoIds = new ArrayList<>();

        for (UploadPhotosRequest.PhotoItem item : request.getPhotos()) {
            GalleryMediaType mediaType = resolveMediaType(item);
            StorageAclContentReference bodyParent =
                    galleryStorageAcl.parent(album, GalleryStorageAcl.Usage.of(mediaType));
            // 行を保存する前に、本人・スコープ・用途・アルバムまで照合する（使えないキーは未発行と同じ 404）。
            // キーと contentType は要求の値ではなく発行時に台帳へ記録した値を保存する。
            StorageAclService.IssuedKey body =
                    storageAclService.requireIssued(item.getR2Key(), userId, aclScope, bodyParent);
            String thumbnailKey = thumbnailKeyOf(item);
            StorageAclService.IssuedKey thumbnail = thumbnailKey != null
                    ? storageAclService.requireIssued(thumbnailKey, userId, aclScope, thumbnailParent) : null;

            // processingStatus を決定
            GalleryProcessingStatus processingStatus;
            if (mediaType == GalleryMediaType.PHOTO) {
                processingStatus = GalleryProcessingStatus.READY;
            } else if (thumbnail != null) {
                processingStatus = GalleryProcessingStatus.READY;
            } else {
                processingStatus = GalleryProcessingStatus.PENDING;
            }

            PhotoEntity entity = PhotoEntity.builder()
                    .albumId(albumId)
                    .r2Key(body.fileKey())
                    .thumbnailR2Key(thumbnail != null ? thumbnail.fileKey() : null)
                    .originalFilename(item.getOriginalFilename())
                    .contentType(body.contentType())
                    .fileSize(item.getFileSize())
                    .caption(item.getCaption())
                    .uploadedBy(userId)
                    .mediaType(mediaType)
                    .processingStatus(processingStatus)
                    .build();

            PhotoEntity saved = photoRepository.save(entity);
            storageAclService.claimPending(body.fileKey(), userId, aclScope, bodyParent,
                    galleryStorageAcl.photoBinding(saved.getId()));
            if (thumbnail != null) {
                storageAclService.claimPending(thumbnail.fileKey(), userId, aclScope, thumbnailParent,
                        galleryStorageAcl.thumbnailBinding(saved.getId()));
            }
            requireStoredObject(body.fileKey());
            if (thumbnail != null) {
                requireStoredObject(thumbnail.fileKey());
            }
            savedPhotoIds.add(saved.getId());
            uploadedPhotos.add(new UploadPhotosResponse.UploadedPhotoInfo(
                    saved.getId(), null, processingStatus.name()));

            // F13 Phase 4-δ: 使用量加算（INSERT 完了を確定とみなす）
            if (item.getFileSize() != null && item.getFileSize() > 0) {
                storageQuotaService.recordUpload(
                        scopeType, scopeId, item.getFileSize(),
                        StorageFeatureType.GALLERY,
                        REFERENCE_TYPE, saved.getId(), userId);
            }
        }

        // 写真カウントを更新
        album.incrementPhotoCount(request.getPhotos().size());
        albumRepository.save(album);

        // サムネイル自動生成イベント発行（トランザクションコミット後に非同期実行）
        eventPublisher.publish(new PhotoUploadEvent(savedPhotoIds));

        log.info("メディアアップロード: albumId={}, count={}", albumId, request.getPhotos().size());

        return new UploadPhotosResponse(
                uploadedPhotos.size(), album.getPhotoCount(), uploadedPhotos);
    }

    /**
     * 写真情報を更新する。
     *
     * <p><b>認可根治戦役 Wave3-B5</b>: 写真が属するアルバムの entity 由来 scope で
     * ADMIN/DEPUTY_ADMIN のみ更新可（id 指定エンドポイントのため digest 等と同じ手本で
     * 写真 → アルバムの順に fetch して scope を解決する）。</p>
     *
     * <p>写真の行をロックして読み、並行するサムネイルの付け替えを古いキーで上書きしない。</p>
     */
    @Transactional
    public PhotoResponse updatePhoto(Long photoId, Long userId, UpdatePhotoRequest request) {
        PhotoEntity entity = lockPhotoOrThrow(photoId);
        PhotoAlbumEntity album =
                albumService.findViewableAlbum(entity.getAlbumId(), userId, GalleryErrorCode.PHOTO_NOT_FOUND);
        accessControlService.checkAdminOrAbove(userId,
                PhotoAlbumService.resolveScopeId(album.getTeamId(), album.getOrganizationId()),
                PhotoAlbumService.resolveScopeType(album.getTeamId()));

        Integer sortOrder = request.getSortOrder() != null ? request.getSortOrder() : entity.getSortOrder();
        entity.update(request.getCaption(), sortOrder);

        PhotoEntity saved = photoRepository.save(entity);
        log.info("写真更新: photoId={}", photoId);
        return galleryMapper.toPhotoResponse(saved);
    }

    /**
     * 写真・動画を削除する。
     *
     * <p><b>F13 Phase 4-δ</b>: DB 削除後に {@link StorageQuotaService#recordDeletion} で
     * 使用量を減算する。スコープはアルバムの teamId / organizationId で決定する。</p>
     *
     * <p><b>認可根治戦役 Wave3-B5</b>: entity 由来 scope の ADMIN/DEPUTY_ADMIN のみ削除可。</p>
     *
     * <p>実体は、この写真に束縛された台帳と一致するキー（本体・サムネイルをそれぞれ判定）だけを失効させて
     * commit 後に消す。一致しないキーは DB の行だけを消し、実体に触らない。投稿者かどうかは照合しない。</p>
     *
     * <p>アルバムの行をロックして登録・編集・他の削除と、写真の行をロックしてサムネイル生成の付け替えと直列にする。
     * ロックの順はアルバム → 写真 → 台帳 → 容量（登録・アルバムの編集と同じ向き）。先にアルバムのIDを通常の読み取りで
     * 引くので、ロックを待った後の読み取りが最新の状態を見るよう READ COMMITTED にする。</p>
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void deletePhoto(Long photoId, Long userId) {
        Long albumId = photoRepository.findAlbumIdById(photoId)
                .orElseThrow(() -> new BusinessException(GalleryErrorCode.PHOTO_NOT_FOUND));
        PhotoAlbumEntity album =
                albumService.lockViewableAlbum(albumId, userId, GalleryErrorCode.PHOTO_NOT_FOUND);
        accessControlService.checkAdminOrAbove(userId,
                PhotoAlbumService.resolveScopeId(album.getTeamId(), album.getOrganizationId()),
                PhotoAlbumService.resolveScopeType(album.getTeamId()));
        PhotoEntity entity = lockPhotoOrThrow(photoId);
        Long fileSize = entity.getFileSize() != null ? entity.getFileSize() : 0L;
        List<String> releasedKeys = galleryStorageAcl.release(List.of(
                galleryStorageAcl.body(album, entity), galleryStorageAcl.thumbnail(album, entity)));

        // アルバムの写真カウントを減算
        album.decrementPhotoCount();
        albumRepository.save(album);

        // F13 Phase 4-δ: 使用量減算
        if (fileSize > 0) {
            StorageScopeType scopeType = album.getTeamId() != null
                    ? StorageScopeType.TEAM : StorageScopeType.ORGANIZATION;
            Long scopeId = album.getTeamId() != null ? album.getTeamId() : album.getOrganizationId();
            storageQuotaService.recordDeletion(
                    scopeType, scopeId, fileSize,
                    StorageFeatureType.GALLERY,
                    REFERENCE_TYPE, photoId, entity.getUploadedBy());
        }

        photoRepository.delete(entity);
        log.info("メディア削除: photoId={}, albumId={}", photoId, entity.getAlbumId());

        if (!releasedKeys.isEmpty()) {
            eventPublisher.publish(new S3ObjectDeleteEvent(releasedKeys));
        }
    }

    /**
     * 個別写真ダウンロード用の Pre-signed URL を生成する。
     *
     * <p><b>認可根治戦役 Wave3-B5</b>: entity 由来 scope のメンバーであることを要求する
     * （ダウンロードは ADMIN 限定ではなく一般メンバーにも許可 — allow_download フラグで
     * さらに絞り込む既存の業務ルールと整合させる）。</p>
     */
    public DownloadResponse getPhotoDownloadUrl(Long photoId, Long userId) {
        PhotoEntity entity = findPhotoOrThrow(photoId);

        PhotoAlbumEntity album =
                albumService.findViewableAlbum(entity.getAlbumId(), userId, GalleryErrorCode.PHOTO_NOT_FOUND);
        scopeContentAccessGate.checkScopeContentAccess(userId,
                PhotoAlbumService.resolveScopeId(album.getTeamId(), album.getOrganizationId()),
                PhotoAlbumService.resolveScopeType(album.getTeamId()));
        // アルバムの allow_download チェック
        if (!album.getAllowDownload()) {
            throw new BusinessException(GalleryErrorCode.DOWNLOAD_NOT_ALLOWED);
        }

        // 台帳と一致しないキー（大文字小文字違いを含む）は署名せず 404
        String downloadUrl = storageAccessService
                .generateDownloadUrlsForList(List.of(galleryStorageAcl.body(album, entity)), Duration.ofMinutes(30))
                .get(entity.getR2Key());
        if (downloadUrl == null) {
            throw new BusinessException(StorageErrorCode.ACL_NOT_FOUND);
        }
        LocalDateTime expiresAt = LocalDateTime.now().plusMinutes(30);

        return new DownloadResponse(downloadUrl, entity.getOriginalFilename(), null, expiresAt);
    }

    /**
     * アルバム一括ダウンロード用の Pre-signed URL を生成する。
     *
     * <p><b>認可根治戦役 Wave3-B5</b>: entity 由来 scope のメンバーであることを要求する。</p>
     */
    public DownloadResponse getAlbumDownloadUrl(Long albumId, Long userId, List<Long> photoIds, int limit) {
        PhotoAlbumEntity album =
                albumService.findViewableAlbum(albumId, userId, GalleryErrorCode.ALBUM_NOT_FOUND);
        scopeContentAccessGate.checkScopeContentAccess(userId,
                PhotoAlbumService.resolveScopeId(album.getTeamId(), album.getOrganizationId()),
                PhotoAlbumService.resolveScopeType(album.getTeamId()));

        if (!album.getAllowDownload()) {
            throw new BusinessException(GalleryErrorCode.DOWNLOAD_NOT_ALLOWED);
        }

        List<PhotoEntity> photos;
        if (photoIds != null && !photoIds.isEmpty()) {
            // 指定された写真IDのみ取得（選択ダウンロード）
            photos = photoRepository.findByAlbumIdAndIdIn(albumId, photoIds);
        } else {
            photos = photoRepository.findByAlbumIdOrderBySortOrder(albumId);
        }

        // limit で最大枚数を制限
        if (photos.size() > limit) {
            photos = photos.subList(0, limit);
        }

        // 台帳の照合は対象全件をまとめて1回だけ行う（写真ごとに引かない）。
        // 動画ファイルはZIPダウンロード対象から除外（サイズが大きいため）
        List<StorageAclDownloadRequest> candidates = photos.stream()
                .filter(photo -> photo.getMediaType() != GalleryMediaType.VIDEO)
                .map(photo -> galleryStorageAcl.body(album, photo))
                .toList();
        Set<Long> allowedPhotoIds = storageAccessService.filterClaimedContentBoundRequests(candidates).stream()
                .map(request -> Long.valueOf(request.attachmentBinding().key()))
                .collect(Collectors.toSet());

        String jobId = UUID.randomUUID().toString();
        int addedCount = 0;

        ByteArrayOutputStream zipOut = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(zipOut)) {
            for (int i = 0; i < photos.size(); i++) {
                PhotoEntity photo = photos.get(i);
                if (!allowedPhotoIds.contains(photo.getId())) {
                    continue;
                }
                byte[] data = r2StorageService.download(photo.getR2Key());
                String entryName = (i + 1) + "_" + photo.getOriginalFilename();
                zos.putNextEntry(new ZipEntry(entryName));
                zos.write(data);
                zos.closeEntry();
                addedCount++;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("ZIP 生成に失敗しました", e);
        }

        String zipKey = "tmp/album-" + albumId + "/" + jobId + ".zip";
        r2StorageService.upload(zipKey, zipOut.toByteArray(), "application/zip");
        String downloadUrl = r2StorageService.generateDownloadUrl(zipKey, Duration.ofHours(1));
        LocalDateTime expiresAt = LocalDateTime.now().plusHours(1);

        return new DownloadResponse(downloadUrl, null, addedCount, expiresAt);
    }

    private GalleryMediaType resolveMediaType(UploadPhotosRequest.PhotoItem item) {
        return item.getMediaType() != null
                ? EnumInputParser.parse(GalleryMediaType.class, item.getMediaType(), "mediaType")
                : GalleryMediaType.PHOTO;
    }

    private String thumbnailKeyOf(UploadPhotosRequest.PhotoItem item) {
        String key = item.getThumbnailR2Key();
        return key == null || key.isBlank() ? null : key;
    }

    private void requireStoredObject(String key) {
        if (!r2StorageService.objectExists(key)) {
            throw new BusinessException(GalleryErrorCode.MEDIA_NOT_FOUND_IN_STORAGE);
        }
    }

    /**
     * 写真エンティティを取得する。存在しない場合は例外をスローする。
     */
    private PhotoEntity findPhotoOrThrow(Long photoId) {
        return photoRepository.findById(photoId)
                .orElseThrow(() -> new BusinessException(GalleryErrorCode.PHOTO_NOT_FOUND));
    }

    /** 写真の行をロックして取得する（呼ぶ時点の条件は {@link PhotoRepository#findByIdForUpdate}）。 */
    private PhotoEntity lockPhotoOrThrow(Long photoId) {
        return photoRepository.findByIdForUpdate(photoId)
                .orElseThrow(() -> new BusinessException(GalleryErrorCode.PHOTO_NOT_FOUND));
    }
}
