package com.mannschaft.app.onboarding.entity;

import com.mannschaft.app.common.BaseEntity;
import com.mannschaft.app.onboarding.OnboardingProgressStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.experimental.SuperBuilder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.DynamicUpdate;

import java.time.LocalDateTime;

/**
 * オンボーディング進捗エンティティ。
 *
 * <p>更新は変わった列だけを書く（{@link DynamicUpdate}）。リマインドのバッチは行ロックを取らずに
 * {@code last_reminded_at} だけを更新するため、全列を書くと並行したステップ完了を巻き戻してしまう。</p>
 */
@Entity
@Table(name = "onboarding_progresses", uniqueConstraints =
        @UniqueConstraint(name = "uq_op_template_user", columnNames = {"template_id", "user_id"}))
@DynamicUpdate
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class OnboardingProgressEntity extends BaseEntity {

    @Column(nullable = false)
    private Long templateId;

    @Column(nullable = false)
    private Long userId;

    @Column(nullable = false, length = 20)
    private String scopeType;

    @Column(nullable = false)
    private Long scopeId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    @Builder.Default
    private OnboardingProgressStatus status = OnboardingProgressStatus.IN_PROGRESS;

    @Column(nullable = false)
    private Short totalSteps;

    @Column(nullable = false)
    @Builder.Default
    private Short completedSteps = 0;

    private LocalDateTime deadlineAt;

    @Column(nullable = false)
    @Builder.Default
    private LocalDateTime startedAt = LocalDateTime.now();

    private LocalDateTime completedAt;

    private LocalDateTime lastRemindedAt;

    /**
     * 完了ステップ数をインクリメントする。
     */
    public void incrementCompletedSteps() {
        this.completedSteps = (short) (this.completedSteps + 1);
    }

    /**
     * 進捗をCOMPLETED状態に変更する。
     */
    public void markCompleted() {
        this.status = OnboardingProgressStatus.COMPLETED;
        this.completedAt = LocalDateTime.now();
    }

    /**
     * 進捗をSKIPPED状態に変更する。
     */
    public void markSkipped() {
        this.status = OnboardingProgressStatus.SKIPPED;
        this.completedAt = LocalDateTime.now();
    }

    /**
     * 進捗をリセットする。
     */
    public void reset() {
        this.status = OnboardingProgressStatus.IN_PROGRESS;
        this.completedSteps = 0;
        this.completedAt = null;
    }

    /**
     * 最終リマインド日時を指定時刻で更新する（日次バッチ用。判定基準時刻と同じ軸で記録する）。
     *
     * @param remindedAt 送信日時（JST の壁時計）
     */
    public void updateLastRemindedAt(LocalDateTime remindedAt) {
        this.lastRemindedAt = remindedAt;
    }
}
