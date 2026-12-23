package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.auth.api.ShiftBudgetPublicationAuditApi;
import com.mannschaft.app.budget.api.ShiftBudgetThresholdConfigApi;
import com.mannschaft.app.notification.api.ShiftBudgetThresholdNoticeApi;
import com.mannschaft.app.role.api.ShiftBudgetThresholdRecipientsApi;
import com.mannschaft.app.shiftbudget.entity.BudgetThresholdAlertEntity;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetAllocationEntity;
import com.mannschaft.app.shiftbudget.repository.BudgetThresholdAlertRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.ExecutionKey;
import com.mannschaft.app.workflow.api.ShiftBudgetAlertWorkflowApi;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class ShiftBudgetPublicationThresholdServiceTest {
    private static final long ALLOCATION_ID = 31L;
    private static final long ORG_ID = 20L;
    private static final long ALERT_ID = 91L;
    private static final long TEAM_ID = 30L;
    private static final BigDecimal AMOUNT = new BigDecimal("80001.25");
    private final ExecutionKey execution = new ExecutionKey(UUID.randomUUID(), 77L, 3L);

    @Mock private ShiftBudgetAllocationRepository allocations;
    @Mock private BudgetThresholdAlertRepository alerts;
    @Mock private ShiftBudgetThresholdConfigApi config;
    @Mock private ShiftBudgetThresholdRecipientsApi recipients;
    @Mock private ShiftBudgetPublicationThresholdOwner owner;
    @Mock private ShiftBudgetThresholdNoticeApi notice;
    @Mock private ShiftBudgetAlertWorkflowApi workflow;
    @Mock private ShiftBudgetPublicationAuditApi audit;
    private ShiftBudgetPublicationThresholdService service;

    @BeforeEach
    void setUp() {
        service = new ShiftBudgetPublicationThresholdService(allocations, alerts, config, recipients, owner,
                notice, workflow, audit);
        given(allocations.findById(ALLOCATION_ID)).willReturn(Optional.of(ShiftBudgetAllocationEntity.builder()
                .organizationId(ORG_ID).teamId(TEAM_ID).allocatedAmount(new BigDecimal("100000"))
                .consumedAmount(BigDecimal.ZERO).build()));
    }

    @Test
    void publicationSnapshotUsesCommittedAmountAndThreshold() {
        given(recipients.findRecipientUserIds(ORG_ID)).willReturn(List.of(40L, 41L));
        given(owner.trigger(ALLOCATION_ID, 80, AMOUNT, List.of(40L, 41L), null, execution))
                .willReturn(Optional.of(new ShiftBudgetPublicationThresholdOwner.Alert(
                        ALERT_ID, ALLOCATION_ID, ORG_ID, TEAM_ID, 80, AMOUNT, 2, null, null, 77L, 3L)));

        service.triggerFromPublicationSnapshot(ALLOCATION_ID, 80, AMOUNT, execution);

        verify(notice).enqueue(ALERT_ID, ORG_ID, ALLOCATION_ID, 80);
        verify(audit).recordOnce(eq(77L), eq(3L), any(), eq("BUDGET_THRESHOLD_ALERT_TRIGGERED"),
                isNull(), eq(TEAM_ID), eq(ORG_ID), contains("80001.25"));
        verifyNoInteractions(config, workflow);
    }

    @Test
    void publicationSnapshotReturnsInsertFailureForRetry() {
        given(recipients.findRecipientUserIds(ORG_ID)).willReturn(List.of());
        given(owner.trigger(ALLOCATION_ID, 80, AMOUNT, List.of(), null, execution))
                .willThrow(new DataIntegrityViolationException("発火行の登録失敗"));

        assertThatThrownBy(() -> service.triggerFromPublicationSnapshot(ALLOCATION_ID, 80, AMOUNT, execution))
                .isInstanceOf(DataIntegrityViolationException.class);
        verifyNoInteractions(config, notice, workflow, audit);
    }

    @Test
    void existingPublicationAlertUsesFixedRecipientsAndTemplate() {
        given(alerts.findByAllocationIdAndThresholdPercent(ALLOCATION_ID, 100))
                .willReturn(Optional.of(mock(BudgetThresholdAlertEntity.class)));
        var stored = new ShiftBudgetPublicationThresholdOwner.Alert(
                ALERT_ID, ALLOCATION_ID, ORG_ID, TEAM_ID, 100, AMOUNT, 2, 71L, null, 77L, 3L);
        given(owner.readExisting(ALLOCATION_ID, 100)).willReturn(Optional.of(stored));
        given(workflow.startOnce(ORG_ID, 71L, ALERT_ID, ALLOCATION_ID, 100)).willReturn(81L);

        service.triggerFromPublicationSnapshot(ALLOCATION_ID, 100, BigDecimal.TEN, execution);

        verify(notice).enqueue(ALERT_ID, ORG_ID, ALLOCATION_ID, 100);
        verify(owner).linkWorkflow(stored, 81L);
        verify(audit).recordOnce(eq(77L), eq(3L), any(), eq("BUDGET_THRESHOLD_ALERT_TRIGGERED"),
                isNull(), eq(TEAM_ID), eq(ORG_ID), contains("80001.25"));
        verifyNoInteractions(config, recipients);
    }
}
