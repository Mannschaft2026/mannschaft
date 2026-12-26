package com.mannschaft.app.onboarding.dto;

import com.mannschaft.app.onboarding.OnboardingCompletionType;
import com.mannschaft.app.onboarding.OnboardingStepType;

import java.time.LocalDateTime;

/**
 * オンボーディングステップ進捗レスポンス。
 *
 * @param canComplete 本人がいまこのステップを完了できるか（種別・順序強制・進捗の状態を加味した判定）
 * @param isLocked    順序強制のため、前のステップが終わるまで進めないか
 */
public record StepProgressResponse(
        Long stepId,
        String title,
        String description,
        OnboardingStepType stepType,
        Long referenceId,
        String referenceUrl,
        Boolean isCompleted,
        LocalDateTime completedAt,
        OnboardingCompletionType completionType,
        LocalDateTime deadlineAt,
        Boolean canComplete,
        Boolean isLocked
) {}
