package com.mannschaft.app.activity.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 活動記録の添付の DL 用署名 URL（{@code GET /api/v1/activities/{activityId}/attachments/{fileId}/download-url}。
 * CMP-261201-2347 A4-5）。
 *
 * @param downloadUrl      署名付き URL
 * @param expiresInSeconds 有効期限（秒）
 */
@Schema(name = "ActivityAttachmentDownloadUrlResponse", description = "活動記録の添付の DL 用署名 URL")
public record ActivityAttachmentDownloadUrlResponse(
        @Schema(description = "署名付き URL", requiredMode = Schema.RequiredMode.REQUIRED)
        String downloadUrl,
        @Schema(description = "有効期限（秒）", requiredMode = Schema.RequiredMode.REQUIRED)
        long expiresInSeconds) {
}
