package com.mannschaft.app.gallery;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.common.visibility.VisibilityErrorCode;
import com.mannschaft.app.gallery.repository.PhotoRepository;
import com.mannschaft.app.gallery.service.GalleryAlbumAccessGuard;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;

/**
 * {@link GalleryAlbumAccessGuard} の例外の変換（CMP-261230-0622）。閲覧不可・対象不在だけを 404 に変え、ほかは通す。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("GalleryAlbumAccessGuard 単体テスト")
class GalleryAlbumAccessGuardTest {

    private static final Long ALBUM_ID = 1L;
    private static final Long PHOTO_ID = 10L;
    private static final Long USER_ID = 100L;

    @Mock private ContentVisibilityChecker contentVisibilityChecker;
    @Mock private PhotoRepository photoRepository;
    @InjectMocks private GalleryAlbumAccessGuard guard;

    private void givenRefusal(RuntimeException thrown) {
        willThrow(thrown).given(contentVisibilityChecker)
                .assertCanView(ReferenceType.PHOTO_ALBUM, ALBUM_ID, USER_ID);
    }

    @ParameterizedTest
    @EnumSource(value = VisibilityErrorCode.class, names = {"VISIBILITY_001", "VISIBILITY_004"})
    @DisplayName("閲覧不可・対象不在は、アルバム ID の入口で GALLERY_001")
    void アルバムの入口は閲覧不可を不在にそろえる(VisibilityErrorCode code) {
        givenRefusal(new BusinessException(code));

        assertThatThrownBy(() -> guard.requireViewableAlbum(ALBUM_ID, USER_ID))
                .extracting("errorCode").isEqualTo(GalleryErrorCode.ALBUM_NOT_FOUND);
    }

    @ParameterizedTest
    @EnumSource(value = VisibilityErrorCode.class, names = {"VISIBILITY_001", "VISIBILITY_004"})
    @DisplayName("閲覧不可・対象不在は、写真 ID の入口で GALLERY_002")
    void 写真の入口は閲覧不可を不在にそろえる(VisibilityErrorCode code) {
        given(photoRepository.findAlbumIdById(PHOTO_ID)).willReturn(Optional.of(ALBUM_ID));
        givenRefusal(new BusinessException(code));

        assertThatThrownBy(() -> guard.requireViewablePhoto(PHOTO_ID, USER_ID))
                .extracting("errorCode").isEqualTo(GalleryErrorCode.PHOTO_NOT_FOUND);
    }

    @Test
    @DisplayName("写真が無ければ GALLERY_002")
    void 写真が無ければ不在() {
        given(photoRepository.findAlbumIdById(PHOTO_ID)).willReturn(Optional.empty());

        assertThatThrownBy(() -> guard.requireViewablePhoto(PHOTO_ID, USER_ID))
                .extracting("errorCode").isEqualTo(GalleryErrorCode.PHOTO_NOT_FOUND);
    }

    @Test
    @DisplayName("それ以外の例外は変えずに投げる")
    void ほかの例外はそのまま() {
        BusinessException other = new BusinessException(CommonErrorCode.COMMON_001);
        givenRefusal(other);
        assertThatThrownBy(() -> guard.requireViewableAlbum(ALBUM_ID, USER_ID)).isSameAs(other);

        IllegalStateException failure = new IllegalStateException("接続断");
        givenRefusal(failure);
        assertThatThrownBy(() -> guard.requireViewableAlbum(ALBUM_ID, USER_ID)).isSameAs(failure);
    }
}
