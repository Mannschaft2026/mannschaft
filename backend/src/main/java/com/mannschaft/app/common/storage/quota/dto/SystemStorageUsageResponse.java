package com.mannschaft.app.common.storage.quota.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 運営向けのスコープ別ストレージ使用量（CMP-261224-1648）。
 *
 * @param scopeName チーム・組織の名前。個人は個人名を出さないので常に null、削除済みのチーム・組織も null
 */
@Schema(description = "運営向けストレージ使用量")
public record SystemStorageUsageResponse(
        @Schema(allowableValues = {"PERSONAL", "TEAM", "ORGANIZATION"}) String scopeType,
        Long scopeId,
        @Schema(nullable = true) String scopeName,
        Long planId,
        @Schema(nullable = true) String planName,
        Long usedBytes,
        Integer fileCount,
        Long includedBytes,
        double usagePercent
) {
}
