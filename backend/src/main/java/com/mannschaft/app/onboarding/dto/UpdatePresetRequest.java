package com.mannschaft.app.onboarding.dto;

import com.mannschaft.app.onboarding.OnboardingPresetCategory;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

/**
 * システムプリセット更新リクエスト。
 */
public record UpdatePresetRequest(
        @Size(max = 100) String name,
        @Size(max = 500) String description,
        OnboardingPresetCategory category,
        @Size(max = 1000) String welcomeMessage,
        Boolean isOrderEnforced,
        @Min(0) @Max(365) Integer deadlineDays,
        String stepsJson,
        Boolean isActive,
        Integer sortOrder
) {}
