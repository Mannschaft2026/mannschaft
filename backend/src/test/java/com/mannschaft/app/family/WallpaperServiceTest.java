package com.mannschaft.app.family;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.storage.PresignedUploadResult;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.S3ObjectDeleteEvent;
import com.mannschaft.app.family.dto.CreateWallpaperRequest;
import com.mannschaft.app.family.dto.UpdateWallpaperStatusRequest;
import com.mannschaft.app.family.dto.WallpaperResponse;
import com.mannschaft.app.family.dto.WallpaperUploadUrlRequest;
import com.mannschaft.app.family.dto.WallpaperUploadUrlResponse;
import com.mannschaft.app.family.entity.TemplateWallpaperEntity;
import com.mannschaft.app.family.repository.TemplateWallpaperRepository;
import com.mannschaft.app.family.service.WallpaperService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
@DisplayName("WallpaperService 単体テスト")
class WallpaperServiceTest {

    private static final String KEY = "template-wallpapers/0f8fad5b-d9cb-469f-a165-70867728950e.png";
    private static final String STATIC_PATH = "/wallpapers/common/white.webp";

    @Mock private TemplateWallpaperRepository templateWallpaperRepository;
    @Mock private ScopeContentAccessGate scopeContentAccessGate;
    @Mock private R2StorageService r2StorageService;
    @Mock private ApplicationEventPublisher eventPublisher;
    @InjectMocks private WallpaperService service;

    private static TemplateWallpaperEntity entity(String key) {
        return TemplateWallpaperEntity.builder()
                .id(1L).templateSlug("family").name("桜").imageUrl(key).thumbnailUrl(key)
                .category(WallpaperCategory.DEFAULT).sortOrder(0).isActive(true).build();
    }

    private static CreateWallpaperRequest createRequest(String image, String thumbnail) {
        return new CreateWallpaperRequest("family", "桜", image, thumbnail, null, null);
    }

    private static void assertCode(Runnable call, String code) {
        assertThatThrownBy(call::run)
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode()).isEqualTo(code));
    }

    @Nested
    @DisplayName("generateUploadUrl")
    class UploadUrl {

        @ParameterizedTest
        @CsvSource({"image/jpeg,jpg", "image/png,png", "image/webp,webp"})
        @DisplayName("専用 prefix のキーを採番して署名付き URL を返す")
        void 採番(String contentType, String extension) {
            given(r2StorageService.generateUploadUrl(anyString(), eq(contentType), any(Duration.class)))
                    .willAnswer(i -> new PresignedUploadResult("https://r2/put", i.getArgument(0), 600));

            WallpaperUploadUrlResponse result = service
                    .generateUploadUrl(new WallpaperUploadUrlRequest(contentType, 10L * 1024 * 1024)).getData();

            assertThat(result.r2Key()).matches("template-wallpapers/[0-9a-f-]{36}\\." + extension);
            assertThat(result.uploadUrl()).isEqualTo("https://r2/put");
            assertThat(result.expiresIn()).isEqualTo(600);
        }

        @ParameterizedTest
        @CsvSource({"image/gif,10", "text/html,10", "image/png,0", "image/png,-1", "image/png,10485761"})
        @DisplayName("許可しない形式・サイズは FAMILY_033")
        void 拒否(String contentType, long fileSize) {
            assertCode(() -> service.generateUploadUrl(new WallpaperUploadUrlRequest(contentType, fileSize)),
                    "FAMILY_033");
            verifyNoInteractions(r2StorageService);
        }
    }

    @Nested
    @DisplayName("createWallpaper")
    class Create {

        @Test
        @DisplayName("実体のあるキーで作成し、応答は署名付き URL")
        void 作成() {
            given(r2StorageService.objectExists(KEY)).willReturn(true);
            given(r2StorageService.getObjectSize(KEY)).willReturn(100L);
            given(r2StorageService.generateDownloadUrl(eq(KEY), any(Duration.class))).willReturn("https://r2/get");
            given(templateWallpaperRepository.save(any(TemplateWallpaperEntity.class)))
                    .willAnswer(i -> i.getArgument(0));

            ApiResponse<WallpaperResponse> result = service.createWallpaper(createRequest(KEY, KEY));

            assertThat(result.getData().getImageUrl()).isEqualTo("https://r2/get");
            assertThat(result.getData().getThumbnailUrl()).isEqualTo("https://r2/get");
            ArgumentCaptor<TemplateWallpaperEntity> saved = ArgumentCaptor.forClass(TemplateWallpaperEntity.class);
            verify(templateWallpaperRepository).save(saved.capture());
            assertThat(saved.getValue().getImageUrl()).isEqualTo(KEY);
        }

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {
                "data:image/png;base64,AAAA", "https://example.com/a.png", STATIC_PATH,
                "profile/user/1/icon/a.png", "template-wallpapers/../a.png", KEY + "/..",
        })
        @DisplayName("採番キー以外は FAMILY_034（画像・サムネイルとも）")
        void キー拒否(String value) {
            assertCode(() -> service.createWallpaper(createRequest(value, value)), "FAMILY_034");
            verify(templateWallpaperRepository, never()).save(any());
        }

        @Test
        @DisplayName("サムネイルだけが不正でも FAMILY_034")
        void サムネイル拒否() {
            given(r2StorageService.objectExists(KEY)).willReturn(true);
            given(r2StorageService.getObjectSize(KEY)).willReturn(100L);
            assertCode(() -> service.createWallpaper(createRequest(KEY, "https://example.com/a.png")), "FAMILY_034");
            verify(templateWallpaperRepository, never()).save(any());
        }

        @Test
        @DisplayName("実体が無ければ FAMILY_034")
        void 実体なし() {
            given(r2StorageService.objectExists(KEY)).willReturn(false);
            assertCode(() -> service.createWallpaper(createRequest(KEY, KEY)), "FAMILY_034");
        }

        @Test
        @DisplayName("実体が上限超過なら FAMILY_033")
        void 実体超過() {
            given(r2StorageService.objectExists(KEY)).willReturn(true);
            given(r2StorageService.getObjectSize(KEY)).willReturn(10L * 1024 * 1024 + 1);
            assertCode(() -> service.createWallpaper(createRequest(KEY, KEY)), "FAMILY_033");
        }
    }

    @Test
    @DisplayName("利用者向け一覧もキーは署名付き URL に変換し、静的パスはそのまま返す")
    void 利用者向け一覧() {
        given(templateWallpaperRepository.findAvailableBySlug("family"))
                .willReturn(List.of(entity(KEY), entity(STATIC_PATH)));
        given(r2StorageService.generateDownloadUrl(eq(KEY), any(Duration.class))).willReturn("https://r2/get");

        List<WallpaperResponse> data = service.getAvailableWallpapers(1L, 2L, "family").getData();

        assertThat(data).extracting(WallpaperResponse::getImageUrl).containsExactly("https://r2/get", STATIC_PATH);
    }

    @Nested
    @DisplayName("updateWallpaperStatus")
    class Status {

        @Test
        @DisplayName("isActive を切り替え、削除しない")
        void 切替() {
            TemplateWallpaperEntity row = entity(STATIC_PATH);
            given(templateWallpaperRepository.findById(1L)).willReturn(Optional.of(row));
            given(templateWallpaperRepository.save(any(TemplateWallpaperEntity.class)))
                    .willAnswer(i -> i.getArgument(0));

            WallpaperResponse result = service
                    .updateWallpaperStatus(1L, new UpdateWallpaperStatusRequest(false)).getData();

            assertThat(result.isActive()).isFalse();
            verify(templateWallpaperRepository, never()).delete(any());
        }

        @Test
        @DisplayName("不在は FAMILY_020")
        void 不在() {
            given(templateWallpaperRepository.findById(1L)).willReturn(Optional.empty());
            assertCode(() -> service.updateWallpaperStatus(1L, new UpdateWallpaperStatusRequest(true)),
                    "FAMILY_020");
        }
    }

    @Nested
    @DisplayName("deleteWallpaper")
    class Delete {

        @Test
        @DisplayName("参照の無いキーは削除イベントを出す")
        void 実体削除() {
            given(templateWallpaperRepository.findById(1L)).willReturn(Optional.of(entity(KEY)));
            given(templateWallpaperRepository.existsByImageUrlOrThumbnailUrl(KEY, KEY)).willReturn(false);

            service.deleteWallpaper(1L);

            ArgumentCaptor<S3ObjectDeleteEvent> event = ArgumentCaptor.forClass(S3ObjectDeleteEvent.class);
            verify(eventPublisher).publishEvent(event.capture());
            assertThat(event.getValue().s3Keys()).containsExactly(KEY);
        }

        @Test
        @DisplayName("他の行が参照中のキーは消さない")
        void 参照中() {
            given(templateWallpaperRepository.findById(1L)).willReturn(Optional.of(entity(KEY)));
            given(templateWallpaperRepository.existsByImageUrlOrThumbnailUrl(KEY, KEY)).willReturn(true);

            service.deleteWallpaper(1L);

            verifyNoInteractions(eventPublisher);
        }

        @Test
        @DisplayName("シードの静的パスは消さない")
        void 静的パス() {
            given(templateWallpaperRepository.findById(1L)).willReturn(Optional.of(entity(STATIC_PATH)));

            service.deleteWallpaper(1L);

            verifyNoInteractions(eventPublisher);
        }

        @Test
        @DisplayName("不在は FAMILY_020")
        void 不在() {
            given(templateWallpaperRepository.findById(1L)).willReturn(Optional.empty());
            assertCode(() -> service.deleteWallpaper(1L), "FAMILY_020");
        }
    }
}
