package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.auth.api.ShiftBudgetPublicationAuditApi;
import com.mannschaft.app.budget.api.ShiftBudgetThresholdConfigApi;
import com.mannschaft.app.common.transaction.NonTransactionalEntryGuard;
import com.mannschaft.app.notification.api.ShiftBudgetThresholdNoticeApi;
import com.mannschaft.app.role.api.ShiftBudgetThresholdRecipientsApi;
import com.mannschaft.app.shiftbudget.repository.BudgetThresholdAlertRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.ExecutionKey;
import com.mannschaft.app.workflow.api.ShiftBudgetAlertWorkflowApi;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/** 公開実行の確定額から、予算・通知・ワークフロー・監査の各所有処理を呼び出す。 */
@Service
@RequiredArgsConstructor
public class ShiftBudgetPublicationThresholdService {
    private static final int WORKFLOW_TRIGGER_THRESHOLD = 100;

    private final ShiftBudgetAllocationRepository allocationRepository;
    private final BudgetThresholdAlertRepository alertRepository;
    private final ShiftBudgetThresholdConfigApi config;
    private final ShiftBudgetThresholdRecipientsApi recipients;
    private final ShiftBudgetPublicationThresholdOwner publicationThresholds;
    private final ShiftBudgetThresholdNoticeApi thresholdNotice;
    private final ShiftBudgetAlertWorkflowApi alertWorkflow;
    private final ShiftBudgetPublicationAuditApi publicationAudit;

    /** 公開の確定額で閾値を発火し、各所有側へ独立して引き渡す。 */
    public void triggerFromPublicationSnapshot(long allocationId, int thresholdPercent, BigDecimal consumedAtTrigger,
                                                ExecutionKey execution) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        if (thresholdPercent != 80 && thresholdPercent != 100 && thresholdPercent != 120) {
            throw new IllegalArgumentException("公開台帳の予算閾値が不正です");
        }
        Objects.requireNonNull(consumedAtTrigger, "consumedAtTrigger");
        Objects.requireNonNull(execution, "execution");
        var allocation = allocationRepository.findById(allocationId).orElse(null);
        if (allocation == null) {
            return;
        }
        var existing = alertRepository.findByAllocationIdAndThresholdPercent(allocationId, thresholdPercent);
        var alert = existing.isPresent()
                ? publicationThresholds.readExisting(allocationId, thresholdPercent)
                : publicationThresholds.trigger(allocationId, thresholdPercent, consumedAtTrigger,
                        recipients.findRecipientUserIds(allocation.getOrganizationId()),
                        thresholdPercent >= WORKFLOW_TRIGGER_THRESHOLD
                                ? config.findWorkflowTemplateId(allocation.getOrganizationId()).orElse(null) : null, execution);
        alert.ifPresent(this::handoffPublicationThreshold);
    }

    private void handoffPublicationThreshold(ShiftBudgetPublicationThresholdOwner.Alert alert) {
        if (alert.recipientCount() > 0) {
            thresholdNotice.enqueue(alert.id(), alert.organizationId(), alert.allocationId(), alert.thresholdPercent());
        }
        if (alert.thresholdPercent() >= WORKFLOW_TRIGGER_THRESHOLD) {
            handoffPublicationWorkflow(alert);
        }
        recordPublicationThresholdAudit(alert, "BUDGET_THRESHOLD_ALERT_TRIGGERED",
                String.format("{\"allocation_id\":%d,\"threshold_percent\":%d,"
                                + "\"consumed_amount\":%s,\"recipient_count\":%d}",
                        alert.allocationId(), alert.thresholdPercent(), alert.consumedAtTrigger(), alert.recipientCount()));
    }

    private void handoffPublicationWorkflow(ShiftBudgetPublicationThresholdOwner.Alert alert) {
        if (alert.workflowTemplateId() == null) {
            recordPublicationThresholdAudit(alert, "WORKFLOW_NOT_CONFIGURED",
                    String.format("{\"allocation_id\":%d,\"reason\":\"over_limit_workflow_id is null\"}", alert.allocationId()));
            return;
        }
        Long linked = alert.workflowRequestId();
        long requestId = linked == null
                ? alertWorkflow.startOnce(alert.organizationId(), alert.workflowTemplateId(), alert.id(),
                        alert.allocationId(), alert.thresholdPercent())
                : linked;
        if (linked == null) {
            publicationThresholds.linkWorkflow(alert, requestId);
        }
        recordPublicationThresholdAudit(alert, "WORKFLOW_STARTED_FROM_BUDGET",
                String.format("{\"allocation_id\":%d,\"alert_id\":%d,\"workflow_id\":%d,"
                                + "\"workflow_request_id\":%d}",
                        alert.allocationId(), alert.id(), alert.workflowTemplateId(), requestId));
    }

    private void recordPublicationThresholdAudit(ShiftBudgetPublicationThresholdOwner.Alert alert,
                                                  String eventType, String metadata) {
        // 閾値行IDは正数で、イベント種別は公開実行の集計用監査と分離されている。
        UUID effectId = new UUID(0x4255444745548000L, Long.MIN_VALUE | alert.id());
        publicationAudit.recordOnce(alert.scheduleId(), alert.generation(), effectId, eventType,
                null, alert.teamId(), alert.organizationId(), metadata);
    }
}
