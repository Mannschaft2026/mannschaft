package com.mannschaft.app.onboarding.dto;

import com.mannschaft.app.onboarding.OnboardingProgressStatus;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * オンボーディング進捗詳細レスポンス。
 *
 * <p>テンプレートが論理削除済みの進捗では {@code templateName}・{@code welcomeMessage} は null、
 * {@code steps} は空になる。</p>
 */
public record OnboardingProgressDetailResponse(
        Long id,
        String scopeType,
        Long scopeId,
        String scopeName,
        String templateName,
        String welcomeMessage,
        OnboardingProgressStatus status,
        Integer totalSteps,
        Integer completedSteps,
        BigDecimal completionRate,
        LocalDateTime deadlineAt,
        LocalDateTime startedAt,
        OffsetDateTime completedAt,
        List<StepProgressResponse> steps
) {

    /** スコープ名（他ドメインの値）を補った写しを返す。 */
    public OnboardingProgressDetailResponse withScopeName(String name) {
        return new OnboardingProgressDetailResponse(id, scopeType, scopeId, name, templateName, welcomeMessage,
                status, totalSteps, completedSteps, completionRate, deadlineAt, startedAt, completedAt, steps);
    }
}
