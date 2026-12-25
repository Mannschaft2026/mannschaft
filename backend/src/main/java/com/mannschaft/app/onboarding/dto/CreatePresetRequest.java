package com.mannschaft.app.onboarding.dto;

import com.mannschaft.app.onboarding.OnboardingPresetCategory;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * システムプリセット作成リクエスト。
 */
public record CreatePresetRequest(
        @NotBlank @Size(max = 100) String name,
        @Size(max = 500) String description,
        @NotNull OnboardingPresetCategory category,
        @Size(max = 1000) String welcomeMessage,
        Boolean isOrderEnforced,
        @Min(0) @Max(365) Integer deadlineDays,
        String stepsJson
) {}
