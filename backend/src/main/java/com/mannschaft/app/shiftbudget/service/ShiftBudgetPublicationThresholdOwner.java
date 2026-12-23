package com.mannschaft.app.shiftbudget.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.shiftbudget.entity.BudgetThresholdAlertEntity;
import com.mannschaft.app.shiftbudget.repository.BudgetThresholdAlertRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.ExecutionKey;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** 公開による閾値発火を予算所有の独立トランザクションで確定する。 */
@Service
@RequiredArgsConstructor
class ShiftBudgetPublicationThresholdOwner {

    private final ShiftBudgetAllocationRepository allocations;
    private final BudgetThresholdAlertRepository alerts;
    private final ObjectMapper mapper;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<Alert> trigger(long allocationId, int threshold, BigDecimal consumed,
                                   List<Long> recipients, Long workflowTemplateId, ExecutionKey execution) {
        var allocation = allocations.findById(allocationId).orElse(null);
        if (allocation == null) {
            return Optional.empty();
        }
        var existing = alerts.findByAllocationIdAndThresholdPercent(allocationId, threshold).orElse(null);
        if (existing != null) {
            if (!existing.isPublicationOwned()) {
                return Optional.empty();
            }
            return Optional.of(toAlert(existing, allocation.getOrganizationId(), allocation.getTeamId()));
        }
        if (allocation.getDeletedAt() != null) {
            return Optional.empty();
        }
        var created = alerts.saveAndFlush(BudgetThresholdAlertEntity.builder()
                .allocationId(allocationId)
                .thresholdPercent(threshold)
                .triggeredAt(LocalDateTime.ofInstant(Instant.now(), UserZoneLocalDateTimeParser.SERVER_ZONE))
                .consumedAmountAtTrigger(consumed)
                .notifiedUserIds(serialize(recipients))
                .publicationOwned(true)
                .publicationScheduleId(execution.scheduleId())
                .publicationGeneration(execution.generation())
                .publicationWorkflowTemplateId(workflowTemplateId)
                .build());
        return Optional.of(toAlert(created, allocation.getOrganizationId(), allocation.getTeamId()));
    }

    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public Optional<Alert> readExisting(long allocationId, int threshold) {
        var allocation = allocations.findById(allocationId).orElse(null);
        if (allocation == null) {
            return Optional.empty();
        }
        return alerts.findByAllocationIdAndThresholdPercent(allocationId, threshold)
                .filter(BudgetThresholdAlertEntity::isPublicationOwned)
                .map(row -> toAlert(row, allocation.getOrganizationId(), allocation.getTeamId()));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void linkWorkflow(Alert alert, long workflowRequestId) {
        var row = alerts.findByIdAndOrganizationIdForUpdate(alert.id(), alert.organizationId()).orElseThrow();
        if (!row.isPublicationOwned() || !Objects.equals(row.getAllocationId(), alert.allocationId())) {
            throw new IllegalStateException("公開閾値のワークフロー書戻し対象が一致しません");
        }
        Long existingRequestId = row.getWorkflowRequestId();
        if (existingRequestId != null && existingRequestId != workflowRequestId) {
            throw new IllegalStateException("公開閾値に異なるワークフローが確定しています");
        }
        row.linkWorkflowRequest(workflowRequestId);
    }

    private Alert toAlert(BudgetThresholdAlertEntity row, long organizationId, Long teamId) {
        try {
            int recipientCount = mapper.readTree(row.getNotifiedUserIds()).size();
            return new Alert(row.getId(), row.getAllocationId(), organizationId, teamId, row.getThresholdPercent(),
                    row.getConsumedAmountAtTrigger(), recipientCount,
                    row.getPublicationWorkflowTemplateId(), row.getWorkflowRequestId(),
                    Objects.requireNonNull(row.getPublicationScheduleId()), Objects.requireNonNull(row.getPublicationGeneration()));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("公開閾値の固定宛先を読めません", e);
        }
    }

    private String serialize(List<Long> recipients) {
        try {
            return mapper.writeValueAsString(recipients);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("公開閾値の宛先を固定できません", e);
        }
    }

    record Alert(long id, long allocationId, long organizationId, Long teamId, int thresholdPercent,
                 BigDecimal consumedAtTrigger, int recipientCount, Long workflowTemplateId, Long workflowRequestId, long scheduleId, long generation) {}
}
