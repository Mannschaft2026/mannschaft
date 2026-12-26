package com.mannschaft.app.onboarding.dto;

import com.mannschaft.app.onboarding.OnboardingStepType;

/**
 * プリセットに含まれるステップ（カタログ用）。
 */
public record PresetStepResponse(
        String title,
        String description,
        OnboardingStepType stepType,
        String referenceUrl,
        Integer deadlineOffsetDays,
        Integer sortOrder
) {}
