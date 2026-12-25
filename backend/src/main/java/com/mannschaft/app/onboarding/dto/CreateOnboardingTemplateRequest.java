package com.mannschaft.app.onboarding.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * オンボーディングテンプレート作成リクエスト。
 */
public record CreateOnboardingTemplateRequest(
        @NotBlank @Size(max = 100) String name,
        @Size(max = 500) String description,
        @Size(max = 1000) String welcomeMessage,
        Boolean isOrderEnforced,
        @Min(0) @Max(365) Integer deadlineDays,
        @Min(0) @Max(365) Integer reminderDaysBefore,
        Boolean isAdminNotifiedOnComplete,
        Boolean isTimelinePostedOnComplete,
        Long presetId,
        @Valid List<CreateStepRequest> steps
) {}
