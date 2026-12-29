package com.mannschaft.app.gallery.service;

import com.mannschaft.app.common.DomainEventPublisher;
import com.mannschaft.app.common.storage.ImageConverter;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.S3ObjectDeleteEvent;
import com.mannschaft.app.common.storage.acl.StorageAccessService;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.gallery.GalleryMediaType;
import com.mannschaft.app.gallery.entity.PhotoAlbumEntity;
import com.mannschaft.app.gallery.entity.PhotoEntity;
import com.mannschaft.app.gallery.repository.PhotoAlbumRepository;
import com.mannschaft.app.gallery.repository.PhotoRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;

/**
 * 写真のサムネイル生成（自動生成・再生成で共用）。
 *
 * <p>原本のキーが保存先台帳と一致する写真だけを読み、毎回新しいキーへ書く。外部ストレージの読み書きは
 * トランザクションの外で行い、台帳の登録・旧サムネイルの失効・写真の行の更新だけを写真1枚ごとの
 * 1トランザクションにまとめる。確定に失敗したら、書いたばかりの実体を消す。</p>
 */
@Slf4j
@Service
public class GalleryThumbnailService {

    private static final int THUMBNAIL_MAX_SIZE = 400;

    private final PhotoRepository photoRepository;
    private final PhotoAlbumRepository albumRepository;
    private final R2StorageService r2StorageService;
    private final GalleryStorageAcl galleryStorageAcl;
    private final StorageAccessService storageAccessService;
    private final StorageAclService storageAclService;
    private final DomainEventPublisher eventPublisher;
    private final TransactionTemplate newTransaction;

    public GalleryThumbnailService(PhotoRepository photoRepository, PhotoAlbumRepository albumRepository,
                                   R2StorageService r2StorageService, GalleryStorageAcl galleryStorageAcl,
                                   StorageAccessService storageAccessService, StorageAclService storageAclService,
                                   DomainEventPublisher eventPublisher,
                                   PlatformTransactionManager transactionManager) {
        this.photoRepository = photoRepository;
        this.albumRepository = albumRepository;
        this.r2StorageService = r2StorageService;
        this.galleryStorageAcl = galleryStorageAcl;
        this.storageAccessService = storageAccessService;
        this.storageAclService = storageAclService;
        this.eventPublisher = eventPublisher;
        this.newTransaction = new TransactionTemplate(transactionManager);
        this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * 写真1枚のサムネイルを作って付け替える。動画・台帳と一致しない写真・読めない画像は何もしない。
     *
     * @param photoId 写真ID
     * @return サムネイルを作って付け替えたら true、対象外で何もしなかったら false
     */
    public boolean generate(Long photoId) {
        PhotoEntity photo = findPhoto(photoId);
        if (photo.getMediaType() == GalleryMediaType.VIDEO) {
            log.debug("動画ファイルのためサムネイル生成をスキップ: photoId={}", photoId);
            return false;
        }
        PhotoAlbumEntity album = albumRepository.findById(photo.getAlbumId())
                .orElseThrow(() -> new IllegalStateException("アルバムが見つかりません: photoId=" + photoId));
        if (storageAccessService
                .filterClaimedContentBoundRequests(List.of(galleryStorageAcl.body(album, photo))).isEmpty()) {
            log.warn("保存先台帳と一致しないためサムネイル生成の対象外: photoId={}", photoId);
            return false;
        }
        // 投稿者（photos.uploaded_by）は NULL になり得るので、所有者は原本の台帳の行から引き継ぐ。
        Long ownerId = storageAclService.findByExactFileKey(photo.getR2Key())
                .map(StorageAclService.IssuedKey::ownerId)
                .orElseThrow(() -> new IllegalStateException("原本の台帳がありません: photoId=" + photoId));

        byte[] originalBytes = r2StorageService.download(photo.getR2Key());
        BufferedImage original;
        ImageConverter.ConversionResult result;
        try {
            original = ImageIO.read(new ByteArrayInputStream(originalBytes));
            if (original == null) {
                log.warn("画像の読み込み失敗（非画像ファイル）: photoId={}", photoId);
                return false;
            }
            // WebP形式でサムネイル生成（失敗時はJPEGフォールバック）
            result = ImageConverter.createThumbnailWebP(originalBytes, THUMBNAIL_MAX_SIZE);
        } catch (IOException e) {
            throw new UncheckedIOException("サムネイル生成失敗: photoId=" + photoId, e);
        }

        String thumbnailKey = galleryStorageAcl.newThumbnailKey(album, result.converted() ? "webp" : "jpg");
        r2StorageService.upload(thumbnailKey, result.data(), result.contentType());
        try {
            newTransaction.executeWithoutResult(status -> attach(album, photoId, ownerId, thumbnailKey,
                    result.contentType(), original));
        } catch (RuntimeException failure) {
            discard(thumbnailKey, failure);
            throw failure;
        }
        log.debug("サムネイル生成完了: photoId={}, thumbKey={}", photoId, thumbnailKey);
        return true;
    }

    private void attach(PhotoAlbumEntity album, Long photoId, Long ownerId, String thumbnailKey,
                        String contentType, BufferedImage original) {
        // 最初に写真の行をロックし、削除・他の生成と直列にする（その間に消えた写真には付けない）。
        PhotoEntity photo = photoRepository.findByIdForUpdate(photoId)
                .orElseThrow(() -> new IllegalStateException("生成中に写真が削除されました: photoId=" + photoId));
        List<String> released = galleryStorageAcl.release(List.of(galleryStorageAcl.thumbnail(album, photo)));
        storageAclService.registerClaimed(List.of(new StorageAclService.ClaimedRegistration(
                thumbnailKey, ownerId, galleryStorageAcl.scope(album), contentType,
                galleryStorageAcl.parent(album, GalleryStorageAcl.Usage.THUMBNAIL),
                galleryStorageAcl.thumbnailBinding(photoId))));
        photo.updateThumbnailAndExif(thumbnailKey, original.getWidth(), original.getHeight(),
                photo.getTakenAt(), photo.getContentType());
        photoRepository.save(photo);
        if (!released.isEmpty()) {
            eventPublisher.publish(new S3ObjectDeleteEvent(released));
        }
    }

    private PhotoEntity findPhoto(Long photoId) {
        return photoRepository.findById(photoId)
                .orElseThrow(() -> new IllegalStateException("写真が見つかりません: photoId=" + photoId));
    }

    /** 確定できなかった実体を消す。消せなくても元の失敗を呼び出し元へ伝える。 */
    private void discard(String thumbnailKey, RuntimeException failure) {
        try {
            r2StorageService.delete(thumbnailKey);
        } catch (RuntimeException deletionFailure) {
            log.warn("確定できなかったサムネイルの削除に失敗: key={}", thumbnailKey, deletionFailure);
            failure.addSuppressed(deletionFailure);
        }
    }
}
