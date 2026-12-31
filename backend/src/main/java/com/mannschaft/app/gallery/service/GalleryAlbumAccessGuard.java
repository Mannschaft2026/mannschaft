package com.mannschaft.app.gallery.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.common.visibility.VisibilityErrorCode;
import com.mannschaft.app.gallery.GalleryErrorCode;
import com.mannschaft.app.gallery.repository.PhotoRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * アルバム・写真の ID を直接受ける入口の門（CMP-261230-0622）。見られないアルバムは、存在しないものと同じ 404 にする。
 *
 * <p>Controller がサービスを呼ぶ前に呼ぶ。拒否の監査（{@code VISIBILITY_DENIED}）はここで残る。
 * {@code @Transactional} は付けない（監査は他ドメインの Repository へ書くため、番人 D-3T に反する）。
 * 取引の中の正の判定は {@link PhotoAlbumService} が例外を投げない {@link ContentVisibilityChecker#canView} で行う。</p>
 */
@Component
@RequiredArgsConstructor
public class GalleryAlbumAccessGuard {

    private final ContentVisibilityChecker contentVisibilityChecker;
    private final PhotoRepository photoRepository;

    /**
     * アルバム ID の入口の門。
     *
     * @throws BusinessException アルバムが無い・見られない場合は {@link GalleryErrorCode#ALBUM_NOT_FOUND}
     */
    public void requireViewableAlbum(Long albumId, Long userId) {
        requireViewable(albumId, userId, GalleryErrorCode.ALBUM_NOT_FOUND);
    }

    /**
     * 写真 ID の入口の門。写真のエンティティは読み込まない。
     *
     * @throws BusinessException 写真が無い・アルバムが無い（論理削除済みを含む）・見られない場合は
     *                           {@link GalleryErrorCode#PHOTO_NOT_FOUND}
     */
    public void requireViewablePhoto(Long photoId, Long userId) {
        Long albumId = photoRepository.findAlbumIdById(photoId)
                .orElseThrow(() -> new BusinessException(GalleryErrorCode.PHOTO_NOT_FOUND));
        requireViewable(albumId, userId, GalleryErrorCode.PHOTO_NOT_FOUND);
    }

    private void requireViewable(Long albumId, Long userId, GalleryErrorCode notFound) {
        try {
            contentVisibilityChecker.assertCanView(ReferenceType.PHOTO_ALBUM, albumId, userId);
        } catch (BusinessException e) {
            if (e.getErrorCode() == VisibilityErrorCode.VISIBILITY_001
                    || e.getErrorCode() == VisibilityErrorCode.VISIBILITY_004) {
                throw new BusinessException(notFound);
            }
            throw e;
        }
    }
}
