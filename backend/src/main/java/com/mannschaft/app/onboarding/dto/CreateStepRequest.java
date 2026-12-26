package com.mannschaft.app.onboarding.dto;

import com.mannschaft.app.onboarding.OnboardingStepType;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * オンボーディングテンプレートステップ作成リクエスト。
 */
public record CreateStepRequest(
        @NotBlank @Size(max = 100) String title,
        @Size(max = 1000) String description,
        @NotNull OnboardingStepType stepType,
        Long referenceId,
        @Size(max = 500) String referenceUrl,
        @Min(0) @Max(365) Integer deadlineOffsetDays,
        @NotNull Integer sortOrder
) {}
