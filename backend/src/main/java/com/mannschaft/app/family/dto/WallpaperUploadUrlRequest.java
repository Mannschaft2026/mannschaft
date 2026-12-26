package com.mannschaft.app.family.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/**
 * 壁紙画像のアップロード URL 発行リクエスト（SYSTEM_ADMIN用）。
 *
 * @param contentType MIME タイプ（image/jpeg・image/png・image/webp）
 * @param fileSize    ファイルサイズ（バイト）
 */
public record WallpaperUploadUrlRequest(@NotBlank String contentType, @NotNull Long fileSize) {
}
