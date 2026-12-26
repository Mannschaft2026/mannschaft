package com.mannschaft.app.common.storage.quota.dto;

import com.mannschaft.app.common.storage.quota.entity.StoragePlanEntity;
import io.swagger.v3.oas.annotations.media.Schema;

/** 運営向けのストレージプラン。料金項目は購入機能ができるまで返さない（CMP-261224-1648）。 */
@Schema(description = "運営向けストレージプラン")
public record StoragePlanAdminResponse(
        Long id,
        String name,
        @Schema(allowableValues = {"ORGANIZATION", "TEAM", "PERSONAL"}) String scopeLevel,
        Long includedBytes,
        @Schema(nullable = true) Long maxBytes,
        Boolean isDefault,
        Short sortOrder
) {

    public static StoragePlanAdminResponse from(StoragePlanEntity plan) {
        return new StoragePlanAdminResponse(plan.getId(), plan.getName(), plan.getScopeLevel(),
                plan.getIncludedBytes(), plan.getMaxBytes(), plan.getIsDefault(), plan.getSortOrder());
    }
}
