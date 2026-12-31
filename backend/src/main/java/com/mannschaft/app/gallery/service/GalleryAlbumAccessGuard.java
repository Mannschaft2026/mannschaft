package com.mannschaft.app.gallery.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.common.visibility.VisibilityErrorCode;
import com.mannschaft.app.gallery.GalleryErrorCode;
import com.mannschaft.app.gallery.repository.PhotoRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.function.Supplier;

/**
 * アルバム・写真の ID を直接受ける入口の門（CMP-261230-0622）。見られないアルバムは、存在しないものと同じ 404 にする。
 *
 * <p>Controller はサービス呼び出しをこの門で包む。先に判定し、通れば操作を実行する（取引は操作の中で始まって終わる）。
 * 操作がその入口の「無い」コードで断ったら、取引の外でもう一度判定する。判定の後に公開範囲が狭められていれば、
 * ここで拒否の監査（{@code VISIBILITY_DENIED}）が残り、同じ 404 が出る。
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
    public <T> T withViewableAlbum(Long albumId, Long userId, Supplier<T> action) {
        return withViewable(albumId, userId, GalleryErrorCode.ALBUM_NOT_FOUND, action);
    }

    /** 戻り値の無い操作向けの {@link #withViewableAlbum(Long, Long, Supplier)}。 */
    public void withViewableAlbum(Long albumId, Long userId, Runnable action) {
        withViewableAlbum(albumId, userId, asSupplier(action));
    }

    /**
     * 写真 ID の入口の門。写真のエンティティは読み込まない。
     *
     * @throws BusinessException 写真が無い・アルバムが無い（論理削除済みを含む）・見られない場合は
     *                           {@link GalleryErrorCode#PHOTO_NOT_FOUND}
     */
    public <T> T withViewablePhoto(Long photoId, Long userId, Supplier<T> action) {
        Long albumId = photoRepository.findAlbumIdById(photoId)
                .orElseThrow(() -> new BusinessException(GalleryErrorCode.PHOTO_NOT_FOUND));
        return withViewable(albumId, userId, GalleryErrorCode.PHOTO_NOT_FOUND, action);
    }

    /** 戻り値の無い操作向けの {@link #withViewablePhoto(Long, Long, Supplier)}。 */
    public void withViewablePhoto(Long photoId, Long userId, Runnable action) {
        withViewablePhoto(photoId, userId, asSupplier(action));
    }

    private static Supplier<Void> asSupplier(Runnable action) {
        return () -> {
            action.run();
            return null;
        };
    }

    private <T> T withViewable(Long albumId, Long userId, GalleryErrorCode notFound, Supplier<T> action) {
        requireViewable(albumId, userId, notFound);
        try {
            return action.get();
        } catch (BusinessException e) {
            if (e.getErrorCode() == notFound) {
                requireViewable(albumId, userId, notFound);
            }
            throw e;
        }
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
