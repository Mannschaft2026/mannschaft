package com.mannschaft.app.onboarding.dto;

import com.mannschaft.app.onboarding.OnboardingProgressStatus;

import java.math.BigDecimal;

/**
 * 進捗の集計値（内部DTO）。プロフィールの自動完了のあと、最新の値を応答へ反映するために使う。
 */
public record OnboardingProgressState(
        OnboardingProgressStatus status,
        Integer completedSteps,
        Integer totalSteps,
        BigDecimal completionRate
) {}
