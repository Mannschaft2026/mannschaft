package com.mannschaft.app.social.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.UUID;

/** サーバーが発行したフレンド操作と、その操作で使用する確定済みの対象ID。 */
public record FollowOperationResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID operationId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant expiresAt,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long targetTeamId) {
}
