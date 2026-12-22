package com.mannschaft.app.recruitment.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Getter;

import java.time.LocalDateTime;
import java.util.List;

/**
 * F03.11 キャンセルポリシーのレスポンス (段階含む)。
 */
@Getter
@AllArgsConstructor
public class CancellationPolicyResponse {

    private final Long id;
    private final String scopeType;
    private final Long scopeId;
    private final String policyName;
    private final Integer freeUntilHoursBefore;
    private final Boolean isTemplatePolicy;
    private final Long createdBy;
    private final LocalDateTime createdAt;
    private final LocalDateTime updatedAt;
    private final List<CancellationPolicyTierResponse> tiers;

    @Schema(description = "有効なテンプレート、保存済みの募集、または確定済み料金の段階から参照されている",
            requiredMode = Schema.RequiredMode.REQUIRED)
    private final Boolean isInUse;
}
