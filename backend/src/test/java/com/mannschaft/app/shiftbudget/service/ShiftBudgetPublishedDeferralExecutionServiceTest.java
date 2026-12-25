package com.mannschaft.app.shiftbudget.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.mannschaft.app.auth.api.ShiftBudgetPublicationAuditApi;
import com.mannschaft.app.shift.api.ShiftBudgetPublicationRequestedEvent;
import com.mannschaft.app.shiftbudget.ShiftBudgetCancelReason;
import com.mannschaft.app.shiftbudget.ShiftBudgetDeferralState;
import com.mannschaft.app.shiftbudget.UuidBytes;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublishedDeferralExecutionService.ClaimedDeferral;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetRateQueryRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetRecordDeferralRepository;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService.CancelOutcome;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationCompletionService.PreparedCompletion;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationDeferralTargetStore.CurrentBinding;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.Attempt;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.CommittedSnapshot;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.Completion;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.DeferralAcknowledgement;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.ExecutionKey;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.OperationKey;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.State;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationCleanup.DeferralReconciliation;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationCleanup.StoredResult;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetRecordDeferralService.ReplayOutcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ShiftBudgetPublishedDeferralExecutionServiceTest {
    private static final UUID DEFERRAL_ID = UUID.randomUUID();
    private static final String OWNER = "deferral-owner";
    private static final long SCHEDULE_ID = 177;
    private static final long TEAM_ID = 178;
    private static final long GENERATION = 8;
    private static final Instant CREATED_AT = Instant.parse("2026-12-08T00:00:00Z");

    private final ClaimedDeferral deferral = new ClaimedDeferral(DEFERRAL_ID, SCHEDULE_ID, CREATED_AT);
    private final ExecutionKey current = new ExecutionKey(UUID.randomUUID(), SCHEDULE_ID, GENERATION);

    @Mock private ShiftBudgetPublicationDeferralTargetStore targets;
    @Mock private ShiftBudgetPublicationCompletionService completion;
    @Mock private ShiftBudgetPublicationCoordinator coordinator;
    @Mock private ShiftBudgetPublicationOperationJournal journal;
    @Mock private ShiftBudgetRecordDeferralRepository deferrals;
    @Mock private ShiftBudgetRateQueryRepository schedules;
    @InjectMocks private ShiftBudgetPublishedDeferralExecutionService service;

    @Test
    void settlesOlderBindingBeforeRebindingAndAtomicallyAcknowledgesCurrentExecution() {
        var previous = new ExecutionKey(UUID.randomUUID(), SCHEDULE_ID, GENERATION - 1);
        published();
        when(deferrals.extend(UuidBytes.toBytes(DEFERRAL_ID), OWNER)).thenReturn(1);
        when(targets.bindOrRenew(DEFERRAL_ID, OWNER, SCHEDULE_ID, GENERATION))
                .thenReturn(Optional.of(previous), Optional.of(current));
        when(completion.prepareDeferralCompletion(eq(event(previous)), any()))
                .thenReturn(new PreparedCompletion(Completion.STALE, 0, false));
        when(coordinator.tryFinishExecution(previous, Completion.STALE)).thenReturn(true);
        when(completion.prepareDeferralCompletion(eq(event(current)), any()))
                .thenReturn(new PreparedCompletion(Completion.SUCCEEDED, 1, false));
        when(journal.tryFinishAndAcknowledgeDeferral(current, Completion.SUCCEEDED, DEFERRAL_ID, OWNER,
                ShiftBudgetDeferralState.REDEFERRED)).thenReturn(DeferralAcknowledgement.ACKNOWLEDGED);

        assertThat(service.replayClaimed(deferral, OWNER)).isEqualTo(ReplayOutcome.REDEFERRED);

        var order = inOrder(targets, completion, coordinator, deferrals, journal);
        order.verify(targets).bindOrRenew(DEFERRAL_ID, OWNER, SCHEDULE_ID, GENERATION);
        order.verify(completion).prepareDeferralCompletion(eq(event(previous)), any());
        order.verify(coordinator).tryFinishExecution(previous, Completion.STALE);
        order.verify(targets).bindOrRenew(DEFERRAL_ID, OWNER, SCHEDULE_ID, GENERATION);
        order.verify(completion).prepareDeferralCompletion(eq(event(current)), any());
        order.verify(journal).tryFinishAndAcknowledgeDeferral(current, Completion.SUCCEEDED, DEFERRAL_ID, OWNER,
                ShiftBudgetDeferralState.REDEFERRED);
    }

    @Test
    void usesTheSameBindingAfterRetryAndUsesCommittedDeferralsToDecideRedeferral() {
        published();
        when(deferrals.extend(UuidBytes.toBytes(DEFERRAL_ID), OWNER)).thenReturn(1);
        when(targets.bindOrRenew(DEFERRAL_ID, OWNER, SCHEDULE_ID, GENERATION)).thenReturn(Optional.of(current));
        when(completion.prepareDeferralCompletion(eq(event(current)), any()))
                .thenThrow(new IllegalStateException("一時的な引き継ぎ障害"))
                .thenReturn(new PreparedCompletion(Completion.HANDED_OFF, 1, false));
        when(journal.tryFinishAndAcknowledgeDeferral(current, Completion.HANDED_OFF, DEFERRAL_ID, OWNER,
                ShiftBudgetDeferralState.REDEFERRED)).thenReturn(DeferralAcknowledgement.ACKNOWLEDGED);

        assertThatThrownBy(() -> service.replayClaimed(deferral, OWNER)).isInstanceOf(IllegalStateException.class)
                .hasMessage("一時的な引き継ぎ障害");
        verifyNoInteractions(journal);
        assertThat(service.replayClaimed(deferral, OWNER)).isEqualTo(ReplayOutcome.REDEFERRED);
    }

    @Test
    void lossOfLeaseDuringHandoffDiscardsWithoutAcknowledgement() {
        published();
        var lease = new AtomicBoolean(true);
        when(deferrals.extend(UuidBytes.toBytes(DEFERRAL_ID), OWNER)).thenAnswer(ignored -> lease.get() ? 1 : 0);
        when(targets.bindOrRenew(DEFERRAL_ID, OWNER, SCHEDULE_ID, GENERATION)).thenReturn(Optional.of(current));
        when(completion.prepareDeferralCompletion(eq(event(current)), any())).thenAnswer(invocation -> {
            lease.set(false);
            invocation.<Runnable>getArgument(1).run();
            throw new AssertionError("所有を失った遅延行の処理を継続した");
        });

        assertThat(service.replayClaimed(deferral, OWNER)).isEqualTo(ReplayOutcome.DISCARDED);
        verifyNoInteractions(journal, coordinator);
    }

    @Test
    void atomicAcknowledgeLossDiscardsAndDoesNotTryNormalSeal() {
        published();
        when(deferrals.extend(UuidBytes.toBytes(DEFERRAL_ID), OWNER)).thenReturn(1);
        when(targets.bindOrRenew(DEFERRAL_ID, OWNER, SCHEDULE_ID, GENERATION)).thenReturn(Optional.of(current));
        when(completion.prepareDeferralCompletion(eq(event(current)), any()))
                .thenReturn(new PreparedCompletion(Completion.SUCCEEDED, 0, false));
        when(journal.tryFinishAndAcknowledgeDeferral(current, Completion.SUCCEEDED, DEFERRAL_ID, OWNER,
                ShiftBudgetDeferralState.REPLAYED)).thenReturn(DeferralAcknowledgement.LEASE_OR_TARGET_LOST);

        assertThat(service.replayClaimed(deferral, OWNER)).isEqualTo(ReplayOutcome.DISCARDED);
        verifyNoInteractions(coordinator);
    }

    @Test
    void currentBindingThatBecomesStaleHandsOffWithoutAcknowledgingTheDeferral() {
        published();
        when(deferrals.extend(UuidBytes.toBytes(DEFERRAL_ID), OWNER)).thenReturn(1);
        when(targets.bindOrRenew(DEFERRAL_ID, OWNER, SCHEDULE_ID, GENERATION)).thenReturn(Optional.of(current));
        when(completion.prepareDeferralCompletion(eq(event(current)), any()))
                .thenReturn(new PreparedCompletion(Completion.STALE, 0, false));
        when(coordinator.tryFinishExecution(current, Completion.STALE)).thenReturn(true);

        assertThatThrownBy(() -> service.replayClaimed(deferral, OWNER)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("再確認");
        verifyNoInteractions(journal);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("CMP-261021-0654 AC-6 締め待ち回収の整合取消の監査だけに理由内訳が載り、再公開の掃除は従来どおり")
    void reconciliationAndPublicationCleanupRetainDistinctStableAuditReceipts() {
        UUID executionId = UUID.nameUUIDFromBytes(
                "publication-deferral-audit".getBytes(StandardCharsets.UTF_8));
        var key = new ExecutionKey(executionId, SCHEDULE_ID, GENERATION);
        var cleanup = mock(ShiftBudgetReservedPublicationCleanup.class);
        var audit = mock(ShiftBudgetPublicationAuditApi.class);
        var effects = new ShiftBudgetPublicationEffects(coordinator, cleanup,
                mock(ShiftBudgetReservedPublicationRecord.class), audit, new ObjectMapper(),
                mock(ShiftBudgetPublicationThresholdService.class));
        var json = JsonNodeFactory.instance.objectNode();
        var cleanupKey = OperationKey.cleanup(executionId, SCHEDULE_ID, GENERATION);
        when(coordinator.readCommitted(key)).thenReturn(new CommittedSnapshot(Optional.empty(),
                List.of(new Attempt(cleanupKey, UUID.randomUUID(), State.COMMITTED, json, CREATED_AT, CREATED_AT))));
        var regular = new CancelOutcome(2, 0, 0, Map.of(37L, 2L), Map.of(),
                Map.of(37L, Map.of(ShiftBudgetCancelReason.RE_PUBLISHED, 2L)));
        var reconciled = new CancelOutcome(1, 0, 0, Map.of(37L, 1L), Map.of(),
                Map.of(37L, Map.of(ShiftBudgetCancelReason.SHIFT_ARCHIVED, 1L)));
        when(cleanup.readStoredResult(json)).thenReturn(new StoredResult(1, regular, Map.of(),
                false, new DeferralReconciliation(reconciled, Map.of())));

        effects.recordCancellationAudits(event(key));
        effects.recordCancellationAudits(event(key));
        var reconciliationKeys = ArgumentCaptor.forClass(UUID.class);
        verify(audit, times(2)).recordOnce(eq(SCHEDULE_ID), eq(GENERATION), reconciliationKeys.capture(),
                eq("SHIFT_BUDGET_CONSUMPTION_CANCELLED"), eq(null), eq(TEAM_ID), eq(37L),
                argThat(metadata -> metadata.contains("DEFERRAL_REPLAY") && metadata.contains("\"cancelled_count\":1")
                        && metadata.contains("\"cancel_reasons\":{\"SHIFT_ARCHIVED\":1}")));
        verify(audit, times(2)).recordOnce(eq(SCHEDULE_ID), eq(GENERATION), eq(executionId),
                eq("SHIFT_BUDGET_CONSUMPTION_CANCELLED"), eq(null), eq(TEAM_ID), eq(37L),
                argThat(metadata -> metadata.contains("RE_PUBLISHED") && metadata.contains("\"cancelled_count\":2")
                        && !metadata.contains("cancel_reasons")));
        var auditKey = reconciliationKeys.getAllValues().getFirst();
        assertThat(reconciliationKeys.getAllValues()).containsExactly(auditKey, auditKey);
        assertThat(auditKey).isNotEqualTo(executionId);
        assertThat(auditKey.version()).isEqualTo(8);
    }

    @Test
    void settlesArchivedBindingBeforeAllowingLegacyCancellation() {
        when(targets.renewExistingBinding(DEFERRAL_ID, OWNER, SCHEDULE_ID))
                .thenReturn(Optional.of(new CurrentBinding(Optional.of(current))));
        when(coordinator.findExecutionCompletion(current)).thenReturn(Optional.empty());
        when(completion.prepareDeferralCompletion(eq(event(current)), any()))
                .thenReturn(new PreparedCompletion(Completion.STALE, 0, false));
        when(coordinator.tryFinishExecution(current, Completion.STALE)).thenReturn(true);
        when(deferrals.extend(UuidBytes.toBytes(DEFERRAL_ID), OWNER)).thenReturn(1);

        assertThat(service.settleNonPublishedBinding(deferral, OWNER, TEAM_ID)).isTrue();

        var order = inOrder(targets, completion, coordinator);
        order.verify(targets).renewExistingBinding(DEFERRAL_ID, OWNER, SCHEDULE_ID);
        order.verify(completion).prepareDeferralCompletion(eq(event(current)), any());
        order.verify(coordinator).tryFinishExecution(current, Completion.STALE);
        verifyNoInteractions(journal);
    }

    @Test
    void archivedBranchDoesNotBeginAnExecutionWithoutABinding() {
        when(targets.renewExistingBinding(DEFERRAL_ID, OWNER, SCHEDULE_ID))
                .thenReturn(Optional.of(new CurrentBinding(Optional.empty())));

        assertThat(service.settleNonPublishedBinding(deferral, OWNER, null)).isTrue();
        verifyNoInteractions(completion, coordinator, journal);
    }

    private void published() {
        when(schedules.findScheduleBasics(SCHEDULE_ID))
                .thenReturn(List.<Object[]>of(new Object[]{TEAM_ID, "PUBLISHED", false, GENERATION}));
    }

    private static ShiftBudgetPublicationRequestedEvent event(ExecutionKey key) {
        return new ShiftBudgetPublicationRequestedEvent(key.executionId(), key.scheduleId(), TEAM_ID,
                key.generation(), null, CREATED_AT);
    }
}
