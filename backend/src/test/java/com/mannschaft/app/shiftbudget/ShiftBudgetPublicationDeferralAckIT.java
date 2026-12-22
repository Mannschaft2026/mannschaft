package com.mannschaft.app.shiftbudget;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.Completion;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.ExecutionKey;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.OperationKey;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static com.mannschaft.app.shiftbudget.ShiftBudgetDeferralState.PENDING;
import static com.mannschaft.app.shiftbudget.ShiftBudgetDeferralState.REDEFERRED;
import static com.mannschaft.app.shiftbudget.ShiftBudgetDeferralState.REPLAYED;
import static com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.DeferralAcknowledgement.ACKNOWLEDGED;
import static com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.DeferralAcknowledgement.LEASE_OR_TARGET_LOST;
import static com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.DeferralAcknowledgement.NOT_READY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ShiftBudgetPublicationDeferralAckIT extends AbstractMySqlIntegrationTest {
    private static final String OWNER = "publication-deferral-ack-owner";
    private static final long GENERATION = 7L;
    private static final long SLOT_ID = 362L;

    @Autowired private ShiftBudgetPublicationOperationJournal journal;
    @Autowired private ObjectMapper mapper;
    @Autowired private TransactionTemplate tx;
    @Autowired private JdbcTemplate jdbc;

    private final UUID deferral = UUID.randomUUID();
    private final long schedule = ThreadLocalRandom.current().nextLong(10_000_000, 100_000_000);
    private final ExecutionKey bound = new ExecutionKey(UUID.randomUUID(), schedule, GENERATION);

    @BeforeEach
    void setUp() {
        // 遅延の原因だった締めイベントは、この更新の判定では参照しない。
        jdbc.update("""
                INSERT INTO shift_budget_record_deferrals
                   (id, shift_id, close_event_id, state, attempt_count, claimed_by, lease_until, created_at)
                VALUES (UUID_TO_BIN(?), ?, UUID_TO_BIN(?), 'PENDING', 1, ?, NOW(6) + INTERVAL 5 MINUTE, NOW(6))
                """, deferral.toString(), schedule, UUID.randomUUID().toString(), OWNER);
        jdbc.update("""
                INSERT INTO shift_budget_publication_deferral_targets
                   (deferral_id, shift_schedule_id, publication_generation, execution_id)
                VALUES (UUID_TO_BIN(?), ?, ?, UUID_TO_BIN(?))
                """, deferral.toString(), schedule, GENERATION, bound.executionId().toString());
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM shift_budget_publication_operations WHERE shift_schedule_id = ?", schedule);
        jdbc.update("DELETE FROM shift_budget_publication_executions WHERE shift_schedule_id = ?", schedule);
        jdbc.update("DELETE FROM shift_budget_publication_deferral_targets WHERE deferral_id = UUID_TO_BIN(?)",
                deferral.toString());
        jdbc.update("DELETE FROM shift_budget_record_deferrals WHERE id = UUID_TO_BIN(?)", deferral.toString());
    }

    @ParameterizedTest
    @EnumSource(value = ShiftBudgetDeferralState.class, names = {"REPLAYED", "REDEFERRED"})
    void closesOnlyAfterCommittedPlanAndReleasedAttempts(ShiftBudgetDeferralState resolution) {
        UUID cleanup = UUID.randomUUID();
        journal.begin(OperationKey.cleanup(bound.executionId(), schedule, GENERATION), cleanup);
        journal.markGranted(cleanup);
        journal.freezePlannedSlots(bound, cleanup, List.of(SLOT_ID));
        commit(cleanup);

        Completion completion = resolution == REPLAYED ? Completion.SUCCEEDED : Completion.HANDED_OFF;
        assertThat(ack(bound, completion, OWNER, resolution)).isEqualTo(NOT_READY);
        journal.markReleased(cleanup);
        assertThat(ack(bound, completion, OWNER, resolution)).isEqualTo(NOT_READY);
        assertBoundPendingWithoutCompletion();

        UUID slot = UUID.randomUUID();
        journal.begin(OperationKey.slot(bound.executionId(), schedule, GENERATION, SLOT_ID), slot);
        journal.markGranted(slot);
        commit(slot);
        assertThat(ack(bound, completion, OWNER, resolution)).isEqualTo(NOT_READY);
        journal.markReleased(slot);

        assertThat(ack(bound, completion, OWNER, resolution)).isEqualTo(ACKNOWLEDGED);
        assertThat(journal.findExecutionCompletion(bound)).contains(completion);
        assertThat(jdbc.queryForMap("""
                SELECT state, claimed_by, lease_until, resolved_at
                  FROM shift_budget_record_deferrals WHERE id = UUID_TO_BIN(?)
                """, deferral.toString()))
                .containsEntry("state", resolution.name()).containsEntry("claimed_by", null)
                .containsEntry("lease_until", null).hasEntrySatisfying("resolved_at",
                        resolvedAt -> assertThat(resolvedAt).isNotNull());
        assertThat(ack(bound, completion, OWNER, resolution)).isEqualTo(LEASE_OR_TARGET_LOST);
    }

    @Test
    void wrongOwnerExpiredLeaseAndWrongBindingRollBackCompletion() {
        assertThat(ack(bound, Completion.SUCCEEDED, "other-owner", REPLAYED)).isEqualTo(LEASE_OR_TARGET_LOST);
        assertBoundPendingWithoutCompletion();

        var unbound = new ExecutionKey(UUID.randomUUID(), schedule, GENERATION + 1);
        assertThat(ack(unbound, Completion.SUCCEEDED, OWNER, REPLAYED)).isEqualTo(LEASE_OR_TARGET_LOST);
        assertThat(journal.findExecutionCompletion(unbound)).isEmpty();

        jdbc.update("""
                UPDATE shift_budget_publication_deferral_targets SET shift_schedule_id = ?
                 WHERE deferral_id = UUID_TO_BIN(?)
                """, schedule + 1, deferral.toString());
        assertThat(ack(bound, Completion.SUCCEEDED, OWNER, REPLAYED)).isEqualTo(LEASE_OR_TARGET_LOST);
        assertThat(ack(new ExecutionKey(bound.executionId(), schedule + 1, GENERATION),
                Completion.SUCCEEDED, OWNER, REPLAYED)).isEqualTo(LEASE_OR_TARGET_LOST);
        assertBoundPendingWithoutCompletion();
        jdbc.update("""
                UPDATE shift_budget_publication_deferral_targets SET shift_schedule_id = ?
                 WHERE deferral_id = UUID_TO_BIN(?)
                """, schedule, deferral.toString());

        jdbc.update("""
                UPDATE shift_budget_record_deferrals SET lease_until = NOW(6) - INTERVAL 1 SECOND
                 WHERE id = UUID_TO_BIN(?)
                """, deferral.toString());
        assertThat(ack(bound, Completion.SUCCEEDED, OWNER, REPLAYED)).isEqualTo(LEASE_OR_TARGET_LOST);
        assertBoundPendingWithoutCompletion();
    }

    @Test
    void doesNotAcknowledgeStaleOrPendingResults() {
        assertThatThrownBy(() -> ack(bound, Completion.STALE, OWNER, REPLAYED))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ack(bound, Completion.SUCCEEDED, OWNER, PENDING))
                .isInstanceOf(IllegalArgumentException.class);
        assertBoundPendingWithoutCompletion();
    }

    private void commit(UUID attempt) {
        tx.executeWithoutResult(status -> journal.completeInCurrentTransaction(attempt, mapper::createObjectNode));
    }

    private ShiftBudgetPublicationOperationJournal.DeferralAcknowledgement ack(
            ExecutionKey key, Completion completion, String owner, ShiftBudgetDeferralState state) {
        return journal.tryFinishAndAcknowledgeDeferral(key, completion, deferral, owner, state);
    }

    private void assertBoundPendingWithoutCompletion() {
        assertThat(journal.findExecutionCompletion(bound)).isEmpty();
        assertThat(jdbc.queryForMap("""
                SELECT state, claimed_by, resolved_at FROM shift_budget_record_deferrals WHERE id = UUID_TO_BIN(?)
                """, deferral.toString()))
                .containsEntry("state", "PENDING").containsEntry("claimed_by", OWNER).containsEntry("resolved_at", null);
    }
}
