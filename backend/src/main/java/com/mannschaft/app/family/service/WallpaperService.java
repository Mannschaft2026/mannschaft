package com.mannschaft.app.family.service;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.PresignedUploadResult;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.S3ObjectDeleteEvent;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.family.FamilyErrorCode;
import com.mannschaft.app.family.WallpaperCategory;
import com.mannschaft.app.family.dto.CreateWallpaperRequest;
import com.mannschaft.app.family.dto.UpdateWallpaperStatusRequest;
import com.mannschaft.app.family.dto.WallpaperUploadUrlRequest;
import com.mannschaft.app.family.dto.WallpaperUploadUrlResponse;
import com.mannschaft.app.family.dto.WallpaperResponse;
import com.mannschaft.app.family.entity.TemplateWallpaperEntity;
import com.mannschaft.app.family.repository.TemplateWallpaperRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class WallpaperService {

    private static final String SCOPE_TYPE_TEAM = "TEAM";

    /** 壁紙画像の R2 キー専用 prefix。これで始まる値だけを R2 キーとして扱う（それ以外はシードの静的パス）。 */
    private static final String KEY_PREFIX = "template-wallpapers/";
    /** 許可する MIME タイプと、採番するキーの拡張子。 */
    private static final Map<String, String> EXTENSIONS =
            Map.of("image/jpeg", "jpg", "image/png", "png", "image/webp", "webp");
    /** サーバーが採番するキーの形（これ以外は作成時に拒否する）。 */
    private static final Pattern ISSUED_KEY = Pattern.compile(
            KEY_PREFIX + "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.(jpg|png|webp)");
    private static final long MAX_BYTES = 10L * 1024 * 1024;
    private static final Duration UPLOAD_TTL = Duration.ofSeconds(600);
    private static final Duration DOWNLOAD_TTL = Duration.ofSeconds(3600);

    private final TemplateWallpaperRepository templateWallpaperRepository;
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final R2StorageService r2StorageService;
    private final ApplicationEventPublisher eventPublisher;

    public ApiResponse<List<WallpaperResponse>> getAvailableWallpapers(Long teamId, Long actorUserId, String templateSlug) {
        // 認可根治 Wave2-2C: 壁紙一覧はチーム内共有データ。非メンバーの閲覧を403で拒否する
        scopeContentAccessGate.checkScopeContentAccess(actorUserId, teamId, SCOPE_TYPE_TEAM);
        List<TemplateWallpaperEntity> wallpapers = templateWallpaperRepository.findAvailableBySlug(templateSlug);
        return ApiResponse.of(wallpapers.stream().map(this::toResponse).toList());
    }

    public ApiResponse<List<WallpaperResponse>> getAllWallpapers() {
        List<TemplateWallpaperEntity> wallpapers = templateWallpaperRepository.findAllByOrderByTemplateSlugAscSortOrderAsc();
        return ApiResponse.of(wallpapers.stream().map(this::toResponse).toList());
    }

    /**
     * 壁紙画像の署名付き PUT URL を発行する。キーはサーバーが採番する。
     */
    public ApiResponse<WallpaperUploadUrlResponse> generateUploadUrl(WallpaperUploadUrlRequest request) {
        String extension = EXTENSIONS.get(request.contentType());
        if (extension == null || request.fileSize() <= 0 || request.fileSize() > MAX_BYTES) {
            throw new BusinessException(FamilyErrorCode.FAMILY_033);
        }
        String key = KEY_PREFIX + UUID.randomUUID() + "." + extension;
        PresignedUploadResult result =
                r2StorageService.generateUploadUrl(key, request.contentType(), UPLOAD_TTL);
        return ApiResponse.of(
                new WallpaperUploadUrlResponse(key, result.uploadUrl(), result.expiresInSeconds()));
    }

    @Transactional
    public ApiResponse<WallpaperResponse> createWallpaper(CreateWallpaperRequest request) {
        WallpaperCategory category = request.getCategory() != null
                ? EnumInputParser.parse(
                        WallpaperCategory.class, request.getCategory().toUpperCase(), "category")
                : WallpaperCategory.DEFAULT;
        verifyUploadedImage(request.getImageUrl());
        verifyUploadedImage(request.getThumbnailUrl());
        TemplateWallpaperEntity entity = TemplateWallpaperEntity.builder()
                .templateSlug(request.getTemplateSlug()).name(request.getName())
                .imageUrl(request.getImageUrl()).thumbnailUrl(request.getThumbnailUrl())
                .category(category).sortOrder(request.getSortOrder() != null ? request.getSortOrder() : 0).build();
        return ApiResponse.of(toResponse(templateWallpaperRepository.save(entity)));
    }

    @Transactional
    public ApiResponse<WallpaperResponse> updateWallpaperStatus(Long id, UpdateWallpaperStatusRequest request) {
        TemplateWallpaperEntity entity = findWallpaper(id);
        entity.changeActive(request.isActive());
        return ApiResponse.of(toResponse(templateWallpaperRepository.save(entity)));
    }

    @Transactional
    public void deleteWallpaper(Long id) {
        TemplateWallpaperEntity entity = findWallpaper(id);
        templateWallpaperRepository.delete(entity);
        // R2 の実体は DB の確定後に消す（失敗しても DB は戻さずログに残す。S3ObjectDeleteEventListener）。
        // 静的パスと、他の行が参照しているキーは消さない。
        List<String> orphanKeys = Stream.of(entity.getImageUrl(), entity.getThumbnailUrl())
                .distinct()
                .filter(key -> key.startsWith(KEY_PREFIX))
                .filter(key -> !templateWallpaperRepository.existsByImageUrlOrThumbnailUrl(key, key))
                .toList();
        if (!orphanKeys.isEmpty()) {
            eventPublisher.publishEvent(new S3ObjectDeleteEvent(orphanKeys));
        }
    }

    private TemplateWallpaperEntity findWallpaper(Long id) {
        return templateWallpaperRepository.findById(id)
                .orElseThrow(() -> new BusinessException(FamilyErrorCode.FAMILY_020));
    }

    /** 採番キーの形で、実体があり、上限内であることを確かめる（署名付き PUT はサイズを縛らないため実体も見る）。 */
    private void verifyUploadedImage(String key) {
        if (key == null || !ISSUED_KEY.matcher(key).matches() || !r2StorageService.objectExists(key)) {
            throw new BusinessException(FamilyErrorCode.FAMILY_034);
        }
        if (r2StorageService.getObjectSize(key) > MAX_BYTES) {
            throw new BusinessException(FamilyErrorCode.FAMILY_033);
        }
    }

    /** R2 キーは署名付き表示 URL に変換し、シードの静的パスはそのまま返す。 */
    private String resolveUrl(String value) {
        return value.startsWith(KEY_PREFIX)
                ? r2StorageService.generateDownloadUrl(value, DOWNLOAD_TTL)
                : value;
    }

    private WallpaperResponse toResponse(TemplateWallpaperEntity entity) {
        return new WallpaperResponse(entity.getId(), entity.getTemplateSlug(), entity.getName(),
                resolveUrl(entity.getImageUrl()), resolveUrl(entity.getThumbnailUrl()), entity.getCategory().name(),
                entity.getSortOrder(), Boolean.TRUE.equals(entity.getIsActive()));
    }
}
