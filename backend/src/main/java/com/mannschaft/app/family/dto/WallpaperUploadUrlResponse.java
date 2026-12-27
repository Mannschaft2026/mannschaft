package com.mannschaft.app.family.dto;

/**
 * 壁紙画像のアップロード URL 発行レスポンス。
 *
 * @param r2Key     サーバーが採番した R2 キー（作成 API の imageUrl / thumbnailUrl に指定する）
 * @param uploadUrl 署名付き PUT URL
 * @param expiresIn URL の有効秒数
 */
public record WallpaperUploadUrlResponse(String r2Key, String uploadUrl, long expiresIn) {
}
