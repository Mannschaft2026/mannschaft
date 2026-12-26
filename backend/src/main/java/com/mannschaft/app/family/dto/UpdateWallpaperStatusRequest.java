package com.mannschaft.app.family.dto;

import jakarta.validation.constraints.NotNull;

/**
 * 壁紙の公開状態の切替リクエスト（SYSTEM_ADMIN用）。
 *
 * @param isActive true=公開、false=非公開
 */
public record UpdateWallpaperStatusRequest(@NotNull Boolean isActive) {
}
