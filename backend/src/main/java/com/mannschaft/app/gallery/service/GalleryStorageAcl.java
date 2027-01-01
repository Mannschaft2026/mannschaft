package com.mannschaft.app.gallery.service;

import com.mannschaft.app.common.storage.acl.StorageAccessService;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclDownloadRequest;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.gallery.GalleryMediaType;
import com.mannschaft.app.gallery.entity.PhotoAlbumEntity;
import com.mannschaft.app.gallery.entity.PhotoEntity;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * ギャラリーのオブジェクトキーと保存先台帳（{@code storage_acls}）の対応を組み立てる唯一の場所。
 *
 * <p>発行・登録・署名・ZIP・削除・サムネイル生成は、scope・親参照（用途＋アルバム）・束縛先（写真ID）を
 * すべてここから受け取る。値は取得済みのアルバム・写真エンティティから作り、HTTP リクエストからは受け取らない。</p>
 */
@Component
@RequiredArgsConstructor
public class GalleryStorageAcl {

    /** アップロードの用途。台帳の親参照の種別に対応し、用途違いの流用を防ぐ。 */
    public enum Usage {
        PHOTO("GALLERY_ALBUM_PHOTO"),
        VIDEO("GALLERY_ALBUM_VIDEO"),
        THUMBNAIL("GALLERY_ALBUM_THUMBNAIL");

        private final String parentType;

        Usage(String parentType) {
            this.parentType = parentType;
        }

        static Usage of(GalleryMediaType mediaType) {
            return mediaType == GalleryMediaType.VIDEO ? VIDEO : PHOTO;
        }
    }

    private static final String BIND_PHOTO = "GALLERY_PHOTO";
    private static final String BIND_THUMBNAIL = "GALLERY_PHOTO_THUMBNAIL";

    private final StorageAccessService storageAccessService;
    private final StorageAclService storageAclService;

    StorageAclScope scope(PhotoAlbumEntity album) {
        return album.getTeamId() != null
                ? StorageAclScope.team(album.getTeamId())
                : StorageAclScope.organization(album.getOrganizationId());
    }

    StorageAclContentReference parent(PhotoAlbumEntity album, Usage usage) {
        return new StorageAclContentReference(usage.parentType, String.valueOf(album.getId()));
    }

    StorageAclAttachmentBinding photoBinding(Long photoId) {
        return new StorageAclAttachmentBinding(BIND_PHOTO, String.valueOf(photoId));
    }

    StorageAclAttachmentBinding thumbnailBinding(Long photoId) {
        return new StorageAclAttachmentBinding(BIND_THUMBNAIL, String.valueOf(photoId));
    }

    /** アルバム配下のオブジェクトキーの接頭辞（{@code gallery/{TEAM|ORGANIZATION}/{scopeId}/album-{albumId}/}）。 */
    String keyPrefix(PhotoAlbumEntity album) {
        StorageAclScope scope = scope(album);
        return "gallery/" + scope.type().name() + "/" + scope.scopeKey() + "/album-" + album.getId() + "/";
    }

    /**
     * サムネイルの新しいキー。{@code /thumbnails/} の下は容量補正の対象外になる。
     * 毎回乱数で作るので、原本や他のオブジェクトを上書きしない。
     */
    String newThumbnailKey(PhotoAlbumEntity album, String extension) {
        return keyPrefix(album) + "thumbnails/" + UUID.randomUUID() + "." + extension;
    }

    /** 写真・動画の本体の照合値。 */
    StorageAclDownloadRequest body(PhotoAlbumEntity album, PhotoEntity photo) {
        return new StorageAclDownloadRequest(photo.getR2Key(), scope(album),
                parent(album, Usage.of(photo.getMediaType())), photoBinding(photo.getId()));
    }

    /** サムネイルの照合値（サムネイルが無ければキーは null で、どの照合にも通らない）。 */
    StorageAclDownloadRequest thumbnail(PhotoAlbumEntity album, PhotoEntity photo) {
        return new StorageAclDownloadRequest(photo.getThumbnailR2Key(), scope(album),
                parent(album, Usage.THUMBNAIL), thumbnailBinding(photo.getId()));
    }

    /**
     * 照合に通ったキーだけを台帳で失効させ、そのキーを返す。実体の削除は呼び出し側が commit 後に行う。
     * 照合に通らないキー（他の写真・他アルバムのもの等）は、台帳にも実体にも触らない。
     */
    List<String> release(List<StorageAclDownloadRequest> attachments) {
        List<String> released = new ArrayList<>();
        for (StorageAclDownloadRequest attachment
                : storageAccessService.filterClaimedContentBoundRequests(attachments)) {
            storageAclService.releaseClaimed(attachment.fileKey(), attachment.attachmentBinding());
            released.add(attachment.fileKey());
        }
        return released;
    }
}
