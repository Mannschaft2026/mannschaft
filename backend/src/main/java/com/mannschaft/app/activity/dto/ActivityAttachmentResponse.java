package com.mannschaft.app.activity.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 活動記録の添付 1 件（{@code GET /api/v1/activities/{activityId}/attachments}。CMP-261201-2347 A4-5）。
 *
 * <p>見られない添付（不在・削除済み・記録と別スコープ・閲覧権限なし）は {@code available=false} だけを返し、
 * {@code name}・{@code downloadDisabled} は null（名前や性質を漏らさない）。</p>
 *
 * @param fileId           添付のファイル ID（記録の保存順）
 * @param available        閲覧できるか
 * @param name             ファイル名（閲覧できるときだけ）
 * @param downloadDisabled DL 禁止（閲覧できるときだけ。true なら download-url は 403）
 */
@Schema(name = "ActivityAttachmentResponse", description = "活動記録の添付 1 件")
public record ActivityAttachmentResponse(
        @Schema(description = "添付のファイル ID（記録の保存順）", requiredMode = Schema.RequiredMode.REQUIRED)
        Long fileId,
        @Schema(description = "閲覧できるか", requiredMode = Schema.RequiredMode.REQUIRED)
        boolean available,
        @Schema(description = "ファイル名（閲覧できるときだけ）", requiredMode = Schema.RequiredMode.REQUIRED, types = {"string", "null"})
        String name,
        @Schema(description = "DL 禁止（閲覧できるときだけ）", requiredMode = Schema.RequiredMode.REQUIRED, types = {"boolean", "null"})
        Boolean downloadDisabled) {
}
