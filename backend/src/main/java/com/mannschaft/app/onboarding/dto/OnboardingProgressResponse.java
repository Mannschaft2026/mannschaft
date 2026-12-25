package com.mannschaft.app.onboarding.dto;

import com.mannschaft.app.onboarding.OnboardingProgressStatus;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * オンボーディング進捗レスポンス（一覧用）。
 */
public record OnboardingProgressResponse(
        Long id,
        UserSummary user,
        String templateName,
        OnboardingProgressStatus status,
        Integer totalSteps,
        Integer completedSteps,
        BigDecimal completionRate,
        LocalDateTime deadlineAt,
        LocalDateTime startedAt,
        LocalDateTime completedAt
) {

    /** 氏名・アバター（他ドメインの値）を補った写しを返す。 */
    public OnboardingProgressResponse withUser(UserSummary summary) {
        return new OnboardingProgressResponse(id, summary, templateName, status, totalSteps, completedSteps,
                completionRate, deadlineAt, startedAt, completedAt);
    }
}
