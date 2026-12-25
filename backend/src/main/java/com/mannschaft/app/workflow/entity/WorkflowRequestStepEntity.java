package com.mannschaft.app.workflow.entity;

import com.mannschaft.app.common.BaseEntity;
import com.mannschaft.app.workflow.ApprovalType;
import com.mannschaft.app.workflow.StepStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.experimental.SuperBuilder;
import lombok.Builder;
import lombok.experimental.SuperBuilder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.Collection;

/**
 * ワークフロー申請ステップエンティティ。申請内の各承認ステップの状態を管理する。
 */
@Entity
@Table(name = "workflow_request_steps")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class WorkflowRequestStepEntity extends BaseEntity {

    @Column(nullable = false)
    private Long requestId;

    @Column(nullable = false)
    private Integer stepOrder;

    /**
     * 承認方式。提出時にテンプレートのステップから写す（提出後にテンプレートを変えても進行中の申請へ影響させない）。
     * null は列の追加前に作られて補完できなかった行（{@link #effectiveApprovalType} で解決する）。
     */
    @Enumerated(EnumType.STRING)
    @Column(length = 10)
    private ApprovalType approvalType;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    @Builder.Default
    private StepStatus status = StepStatus.WAITING;

    private LocalDateTime completedAt;

    /**
     * 判定に使う承認方式を返す。未保存（null）の行だけテンプレートの同じ順序のステップの方式を使い、
     * それも無ければ全員承認（{@link ApprovalType#ALL}）とみなす（1 人の承認で通る抜け道を作らない安全側）。
     *
     * @param templateSteps テンプレートの現在のステップ（{@link #approvalType} があるときは参照しない）
     */
    public ApprovalType effectiveApprovalType(Collection<WorkflowTemplateStepEntity> templateSteps) {
        if (approvalType != null) {
            return approvalType;
        }
        return templateSteps.stream()
                .filter(templateStep -> templateStep.getStepOrder().equals(stepOrder))
                .map(WorkflowTemplateStepEntity::getApprovalType)
                .findFirst()
                .orElse(ApprovalType.ALL);
    }

    /**
     * ステップを進行中にする。
     */
    public void startProgress() {
        this.status = StepStatus.IN_PROGRESS;
    }

    /**
     * ステップを承認済みにする。
     */
    public void approve() {
        this.status = StepStatus.APPROVED;
        this.completedAt = LocalDateTime.now();
    }

    /**
     * ステップを却下する。
     */
    public void reject() {
        this.status = StepStatus.REJECTED;
        this.completedAt = LocalDateTime.now();
    }

    /**
     * ステップをスキップする。
     */
    public void skip() {
        this.status = StepStatus.SKIPPED;
        this.completedAt = LocalDateTime.now();
    }
}
