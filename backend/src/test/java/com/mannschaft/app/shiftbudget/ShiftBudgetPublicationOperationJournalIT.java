package com.mannschaft.app.shiftbudget;

import static com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.State.ABORTED;
import static com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.State.COMMITTED;
import static com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.State.GRANTED;
import static com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.State.PENDING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.mannschaft.app.common.UuidV7;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.Completion;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.ExecutionAlreadyFinishedException;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.ExecutionKey;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.OperationKey;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.StaleCursor;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ShiftBudgetPublicationOperationJournalIT extends AbstractMySqlIntegrationTest {

    @Autowired ShiftBudgetPublicationOperationJournal journal;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired EntityManager entityManager;
    @Autowired EntityManagerFactory entityManagerFactory;

    private final List<UUID> executionIds = new ArrayList<>();

    @BeforeAll
    static void createWriteProbe(@Autowired JdbcTemplate jdbc) {
        jdbc.execute("CREATE TABLE it_sb_publication_write (id VARCHAR(36) PRIMARY KEY, amount BIGINT NOT NULL)");
    }

    @AfterAll
    static void dropWriteProbe(@Autowired JdbcTemplate jdbc) {
        jdbc.execute("DROP TABLE it_sb_publication_write");
    }

    @AfterEach
    void deleteOwnedExecutions() {
        for (UUID executionId : executionIds) {
            jdbc.update("DELETE FROM shift_budget_publication_operations WHERE execution_id = UUID_TO_BIN(?)",
                    executionId.toString());
            jdbc.update("DELETE FROM shift_budget_publication_executions WHERE execution_id = UUID_TO_BIN(?)",
                    executionId.toString());
        }
    }

    private UUID createExecutionId() {
        UUID executionId = UuidV7.generate();
        executionIds.add(executionId);
        return executionId;
    }

    @Test
    void 月次締めと同じHibernate統計で台帳のロック読取と更新を数える() {
        var statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        boolean wasEnabled = statistics.isStatisticsEnabled();
        var key = OperationKey.cleanup(createExecutionId(), 112, 1);
        UUID id = UuidV7.generate();
        var result = JsonNodeFactory.instance.objectNode();
        result.putArray("項目").add("予算").add(7);
        statistics.setStatisticsEnabled(true);
        try {
            // 月次締めの文数試験と同じ統計。共有カウンタは消さず各段階の増分だけを計る。
            long before = statistics.getPrepareStatementCount();
            assertThat(journal.begin(key, id).state()).isEqualTo(PENDING);
            assertThat(statistics.getPrepareStatementCount() - before)
                    .as("実行の登録とロック確認、試行のINSERTと行ロックによる再読").isEqualTo(4);

            before = statistics.getPrepareStatementCount();
            assertThat(journal.markGranted(id).state()).isEqualTo(GRANTED);
            assertThat(statistics.getPrepareStatementCount() - before).as("予約取得のロック・更新・再読").isEqualTo(3);

            before = statistics.getPrepareStatementCount();
            var committed = tx().execute(status -> journal.completeInCurrentTransaction(id, () -> result));
            assertThat(committed.result()).isEqualTo(result);
            assertThat(statistics.getPrepareStatementCount() - before).as("確定のロック・JSON保存・再読").isEqualTo(3);

            before = statistics.getPrepareStatementCount();
            assertThat(journal.markReleased(id).releasedAt()).isNotNull();
            assertThat(journal.find(id).orElseThrow().result()).isEqualTo(result);
            assertThat(statistics.getPrepareStatementCount() - before).as("解放の3文と再配信用の1文").isEqualTo(4);
        } finally {
            statistics.setStatisticsEnabled(wasEnabled);
        }
    }

    @Test
    void erasesOnlyReleasedOperationsOfTheWithdrawnUserInFinishedExecutions() {
        var finished = new ExecutionKey(createExecutionId(), 118, 2);
        var open = new ExecutionKey(createExecutionId(), 119, 2);
        long withdrawn = 381;
        long other = 382;
        completeAndRelease(OperationKey.cleanup(finished.executionId(), finished.scheduleId(), finished.generation()));
        var completedKey = OperationKey.record(finished.executionId(), finished.scheduleId(), finished.generation(),
                281, withdrawn);
        UUID completed = completeAndRelease(completedKey);
        UUID unaffected = completeAndRelease(OperationKey.record(finished.executionId(), finished.scheduleId(),
                finished.generation(), 281, other));
        assertThat(journal.tryFinishExecution(finished, Completion.SUCCEEDED)).isTrue();

        completeAndRelease(OperationKey.cleanup(open.executionId(), open.scheduleId(), open.generation()));
        UUID releasedButReplayable = completeAndRelease(OperationKey.record(open.executionId(), open.scheduleId(),
                open.generation(), 282, withdrawn));
        UUID pending = journal.begin(OperationKey.record(open.executionId(), open.scheduleId(), open.generation(),
                283, withdrawn), UuidV7.generate()).id();
        UUID granted = journal.begin(OperationKey.record(open.executionId(), open.scheduleId(), open.generation(),
                284, withdrawn), UuidV7.generate()).id();
        journal.markGranted(granted);
        UUID unreleased = journal.begin(OperationKey.record(open.executionId(), open.scheduleId(), open.generation(),
                285, withdrawn), UuidV7.generate()).id();
        journal.abort(unreleased);

        assertThat(journal.tryFinishExecution(open, Completion.HANDED_OFF)).isFalse();
        assertThat(journal.findExecutionCompletion(open)).isEmpty();
        assertThat(journal.eraseWithdrawnUserOperations(withdrawn))
                .isEqualTo(new ShiftBudgetPublicationOperationJournal.Erasure(1, true));
        assertThat(journal.find(completed)).isEmpty();
        assertThat(journal.find(unaffected)).isPresent();
        assertThat(journal.find(releasedButReplayable)).isPresent();
        assertThat(journal.find(pending).orElseThrow().state()).isEqualTo(PENDING);
        assertThat(journal.find(granted).orElseThrow().state()).isEqualTo(GRANTED);
        assertThat(journal.find(unreleased).orElseThrow().releasedAt()).isNull();
        assertThatExceptionOfType(ExecutionAlreadyFinishedException.class)
                .isThrownBy(() -> journal.begin(completedKey, UuidV7.generate()))
                .satisfies(failure -> assertThat(failure.completion()).isEqualTo(Completion.SUCCEEDED));
        assertThat(journal.eraseWithdrawnUserOperations(withdrawn))
                .isEqualTo(new ShiftBudgetPublicationOperationJournal.Erasure(0, true));

        for (UUID attempt : List.of(pending, granted, unreleased)) {
            journal.abort(attempt);
            journal.markReleased(attempt);
        }
        assertThat(journal.tryFinishExecution(open, Completion.HANDED_OFF)).isTrue();
        assertThat(journal.eraseWithdrawnUserOperations(withdrawn))
                .isEqualTo(new ShiftBudgetPublicationOperationJournal.Erasure(4, false));
        assertThat(journal.eraseWithdrawnUserOperations(withdrawn))
                .isEqualTo(new ShiftBudgetPublicationOperationJournal.Erasure(0, false));
    }

    @Test
    void plannedSlotsStayFixedAndCannotSealWithMissingOrAbortedResults() {
        var key = new ExecutionKey(createExecutionId(), 122, 3);
        var cleanup = OperationKey.cleanup(key.executionId(), key.scheduleId(), key.generation());
        UUID cleanupId = journal.begin(cleanup, UuidV7.generate()).id();
        assertThat(journal.readPlannedSlots(key)).isEmpty();
        assertThatIllegalStateException().isThrownBy(() -> journal.freezePlannedSlots(key, cleanupId, List.of(10L)));
        journal.markGranted(cleanupId);
        assertThat(journal.freezePlannedSlots(key, cleanupId, List.of(11L, 10L, 10L))).containsExactly(11L, 10L);
        assertThat(journal.freezePlannedSlots(key, cleanupId, List.of(10L, 12L))).containsExactly(11L, 10L);
        assertThatIllegalArgumentException()
                .isThrownBy(() -> journal.freezePlannedSlots(key, cleanupId, List.of(-1L)));
        tx().executeWithoutResult(status -> journal.completeInCurrentTransaction(cleanupId,
                () -> JsonNodeFactory.instance.objectNode()));
        journal.markReleased(cleanupId);
        assertThat(journal.tryFinishExecution(key, Completion.SUCCEEDED)).isFalse();

        var unexpected = OperationKey.slot(key.executionId(), key.scheduleId(), key.generation(), 12L);
        assertThatIllegalArgumentException().isThrownBy(() -> journal.begin(unexpected, UuidV7.generate()));
        completeAndRelease(OperationKey.slot(key.executionId(), key.scheduleId(), key.generation(), 10L));
        assertThat(journal.tryFinishExecution(key, Completion.HANDED_OFF)).isFalse();
        var last = OperationKey.slot(key.executionId(), key.scheduleId(), key.generation(), 11L);
        UUID abandoned = journal.begin(last, UuidV7.generate()).id();
        journal.markGranted(abandoned);
        journal.abortIfStale(abandoned, Instant.now().plusSeconds(60));
        journal.markReleased(abandoned);
        assertThat(journal.tryFinishExecution(key, Completion.SUCCEEDED)).isFalse();

        UUID lastId = journal.begin(last, UuidV7.generate()).id();
        journal.markGranted(lastId);
        tx().executeWithoutResult(status -> journal.completeInCurrentTransaction(lastId,
                () -> JsonNodeFactory.instance.objectNode()));
        assertThat(journal.tryFinishExecution(key, Completion.SUCCEEDED)).isFalse();
        journal.markReleased(lastId);
        assertThat(journal.tryFinishExecution(key, Completion.SUCCEEDED)).isTrue();
        assertThat(journal.readPlannedSlots(key)).contains(List.of(11L, 10L));
    }

    @Test
    void emptyPlanStillRequiresCleanupToCommitBeforeSuccess() {
        var key = new ExecutionKey(createExecutionId(), 123, 3);
        var cleanup = OperationKey.cleanup(key.executionId(), key.scheduleId(), key.generation());
        UUID abandoned = journal.begin(cleanup, UuidV7.generate()).id();
        journal.markGranted(abandoned);
        assertThat(journal.freezePlannedSlots(key, abandoned, List.of())).isEmpty();
        assertThat(journal.readPlannedSlots(key)).contains(List.of());
        journal.abort(abandoned);
        journal.markReleased(abandoned);
        assertThat(journal.tryFinishExecution(key, Completion.SUCCEEDED)).isFalse();

        UUID cleanupId = journal.begin(cleanup, UuidV7.generate()).id();
        journal.markGranted(cleanupId);
        assertThat(journal.freezePlannedSlots(key, cleanupId, List.of(10L))).isEmpty();
        tx().executeWithoutResult(status -> journal.completeInCurrentTransaction(cleanupId,
                () -> JsonNodeFactory.instance.objectNode()));
        journal.markReleased(cleanupId);
        assertThat(journal.tryFinishExecution(key, Completion.SUCCEEDED)).isTrue();
    }

    @Test
    void stalePlanCanLeaveUnstartedTargetsButCannotCloseWithAnUnreleasedAttempt() {
        var key = new ExecutionKey(createExecutionId(), 124, 3);
        var cleanup = OperationKey.cleanup(key.executionId(), key.scheduleId(), key.generation());
        UUID attempt = journal.begin(cleanup, UuidV7.generate()).id();
        journal.markGranted(attempt);
        assertThat(journal.freezePlannedSlots(key, attempt, List.of(10L))).containsExactly(10L);
        journal.abort(attempt);
        assertThat(journal.tryFinishExecution(key, Completion.STALE)).isFalse();
        journal.markReleased(attempt);
        assertThat(journal.tryFinishExecution(key, Completion.STALE)).isTrue();
    }

    @Test
    void completionIsIdempotentAndCannotBeReplacedByAnotherScopeOrOutcome() {
        var execution = new ExecutionKey(createExecutionId(), 121, 5);

        assertThat(journal.tryFinishExecution(execution, Completion.STALE)).isTrue();
        assertThat(journal.tryFinishExecution(execution, Completion.STALE)).isTrue();
        assertThat(journal.findExecutionCompletion(execution)).contains(Completion.STALE);
        assertThatIllegalStateException()
                .isThrownBy(() -> journal.tryFinishExecution(execution, Completion.SUCCEEDED));
        var otherScope = new ExecutionKey(execution.executionId(), execution.scheduleId(), execution.generation() + 1);
        assertThatIllegalArgumentException().isThrownBy(() -> journal.findExecutionCompletion(otherScope));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> journal.tryFinishExecution(otherScope, Completion.STALE));
    }

    @Test
    void startingAnOperationAndFinishingTheSameExecutionCannotBothWin() throws Exception {
        var execution = new ExecutionKey(createExecutionId(), 122, 5);
        var operation = OperationKey.cleanup(execution.executionId(), execution.scheduleId(), execution.generation());
        UUID attemptId = UuidV7.generate();
        var start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var begin = executor.submit(() -> {
                await(start);
                try {
                    journal.begin(operation, attemptId);
                    return true;
                } catch (ExecutionAlreadyFinishedException failure) {
                    assertThat(failure.completion()).isEqualTo(Completion.STALE);
                    return false;
                }
            });
            var finish = executor.submit(() -> {
                await(start);
                return journal.tryFinishExecution(execution, Completion.STALE);
            });
            start.countDown();
            boolean began = begin.get(10, TimeUnit.SECONDS);
            boolean finished = finish.get(10, TimeUnit.SECONDS);
            assertThat(began).isNotEqualTo(finished);
            assertThat(journal.find(attemptId).isPresent()).isEqualTo(began);
            assertThat(journal.findExecutionCompletion(execution).isPresent()).isEqualTo(finished);
        }
    }

    private UUID completeAndRelease(OperationKey key) {
        UUID attempt = journal.begin(key, UuidV7.generate()).id();
        journal.markGranted(attempt);
        tx().executeWithoutResult(status -> journal.completeInCurrentTransaction(attempt,
                () -> JsonNodeFactory.instance.objectNode().put("count", 1)));
        journal.markReleased(attempt);
        return attempt;
    }

    @Test
    void requiresDurableCleanupAndReplaysCommittedResultWithoutReapplyingBudgetWrite() {
        UUID execution = createExecutionId();
        UUID cleanup = UuidV7.generate();
        UUID record = UuidV7.generate();
        var recordKey = OperationKey.record(execution, 101, 0, 201, 301);
        var cleanupKey = OperationKey.cleanup(execution, 101, 0);
        var result = JsonNodeFactory.instance.objectNode().put("count", 1);

        assertThatIllegalStateException().isThrownBy(() -> journal.begin(recordKey, record));
        journal.begin(cleanupKey, cleanup);
        journal.markGranted(cleanup);
        assertThatIllegalStateException().isThrownBy(() -> journal.begin(recordKey, record));
        assertThat(tx().execute(status -> journal.completeInCurrentTransaction(cleanup, () -> result)).state())
                .isEqualTo(COMMITTED);

        assertThat(journal.begin(recordKey, record).state()).isEqualTo(PENDING);
        journal.markGranted(record);
        assertThat(tx().execute(status -> journal.completeInCurrentTransaction(record, () -> {
            write(record, 17);
            return result;
        })).result()).isEqualTo(result);
        var retry = journal.begin(recordKey, UuidV7.generate());
        assertThat(retry.id()).isEqualTo(record);
        assertThat(retry.result()).isEqualTo(result);
        assertThat(journal.find(record)).contains(retry);
        assertThat(tx().execute(status -> journal.completeInCurrentTransaction(record, () -> {
            throw new AssertionError("二重計上");
        })).state()).isEqualTo(COMMITTED);
        assertThat(writes(record)).isOne();

        // 同世代の締め解除後に別の永続実行IDで再処理できる。
        var replay = OperationKey.cleanup(createExecutionId(), 101, 0);
        assertThat(journal.begin(replay, UuidV7.generate()).state()).isEqualTo(PENDING);
    }

    @Test
    void abortedAttemptCannotWriteAfterAnotherAttemptAcquiresTheSameKey() {
        var key = OperationKey.cleanup(createExecutionId(), 102, 5);
        UUID stale = UuidV7.generate();
        UUID current = UuidV7.generate();
        journal.begin(key, stale);
        journal.markGranted(stale);
        assertThat(journal.abort(stale).state()).isEqualTo(ABORTED);
        assertThat(journal.begin(key, current).id()).isEqualTo(current);
        assertThat(journal.begin(key, stale).state()).isEqualTo(ABORTED);
        assertThat(journal.markGranted(stale).state()).isEqualTo(ABORTED);
        assertThat(tx().execute(status -> journal.completeInCurrentTransaction(stale, () -> {
            throw new AssertionError("中止済み試行の遅延更新");
        })).state()).isEqualTo(ABORTED);
        assertThatIllegalStateException().isThrownBy(() -> journal.markReleased(current));
        var released = journal.markReleased(stale);
        assertThat(released.releasedAt()).isNotNull();
        assertThat(journal.markReleased(stale)).isEqualTo(released);
        assertThat(journal.findUnreleased(100)).noneMatch(attempt -> attempt.id().equals(stale));
        assertThat(journal.find(current).orElseThrow().state()).isEqualTo(PENDING);
        assertThat(journal.findOpen(100)).anyMatch(attempt -> attempt.id().equals(current));
        assertThat(journal.findOpen(100)).noneMatch(attempt -> attempt.id().equals(stale));
    }

    @Test
    void rollsBackWriteAndJournalTogetherWhenTheOwnerTransactionFails() {
        var key = OperationKey.cleanup(createExecutionId(), 103, 1);
        UUID attempt = UuidV7.generate();
        journal.begin(key, attempt);
        journal.markGranted(attempt);
        var result = JsonNodeFactory.instance.objectNode().put("count", 1);

        assertThatIllegalStateException().isThrownBy(() -> tx().executeWithoutResult(status -> {
            assertThat(journal.completeInCurrentTransaction(attempt, () -> {
                write(attempt, -10);
                return result;
            }).state()).isEqualTo(COMMITTED);
            throw new IllegalStateException("予算側コミット直前の失敗");
        }));
        assertThat(writes(attempt)).isZero();
        assertThat(journal.find(attempt).orElseThrow().state()).isEqualTo(GRANTED);
        assertThat(journal.find(attempt).orElseThrow().result()).isNull();
        assertThat(journal.abort(attempt).state()).isEqualTo(ABORTED);
        assertThat(journal.findUnreleased(100)).anyMatch(row -> row.id().equals(attempt));
    }

    @Test
    void concurrentRequestsCanOnlyOpenOneLiveAttemptPerOperation() throws Exception {
        var key = OperationKey.cleanup(createExecutionId(), 104, 1);
        UUID first = UuidV7.generate();
        UUID second = UuidV7.generate();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = executor.submit(() -> journal.begin(key, first));
            var b = executor.submit(() -> journal.begin(key, second));
            assertThat(a.get(10, TimeUnit.SECONDS).id()).isEqualTo(b.get(10, TimeUnit.SECONDS).id());
        }
    }

    @Test
    void findsOldestOpenAttemptsUpToCutoffAndRecordsAnAbortBeforeRelease() {
        Instant cutoff = recoveryCutoff();
        var oldGrantedKey = OperationKey.cleanup(createExecutionId(), 106, 1);
        var duePendingKey = OperationKey.cleanup(createExecutionId(), 107, 1);
        var freshPendingKey = OperationKey.cleanup(createExecutionId(), 108, 1);
        UUID oldGranted = UuidV7.generate();
        UUID duePending = UuidV7.generate();
        UUID freshPending = UuidV7.generate();
        journal.begin(oldGrantedKey, oldGranted);
        journal.markGranted(oldGranted);
        setTouchedAt(oldGranted, cutoff.minusSeconds(1));
        journal.begin(duePendingKey, duePending);
        setTouchedAt(duePending, cutoff);
        journal.begin(freshPendingKey, freshPending);

        assertThat(journal.findStaleOpen(cutoff, 1))
                .extracting(ShiftBudgetPublicationOperationJournal.Attempt::id).containsExactly(oldGranted);
        assertThat(journal.findStaleOpen(cutoff, 10))
                .extracting(ShiftBudgetPublicationOperationJournal.Attempt::id).containsExactly(oldGranted, duePending);
        assertThat(journal.abortIfStale(freshPending, cutoff).state()).isEqualTo(PENDING);
        var aborted = journal.abortIfStale(duePending, cutoff);
        assertThat(aborted.state()).isEqualTo(ABORTED);
        assertThat(aborted.releasedAt()).isNull();
        assertThat(journal.find(duePending)).contains(aborted);
        assertThat(journal.findUnreleased(100)).contains(aborted);
        assertThat(journal.findStaleOpen(cutoff, 10)).doesNotContain(aborted);
        assertThat(journal.abortIfStale(oldGranted, cutoff).state()).isEqualTo(ABORTED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"-04:00", "+09:00"})
    void stalePagesUseTimeThenBinaryTrialIdAndExcludeRowsAfterCutoff(String sessionZone) {
        Instant cutoff = recoveryCutoff();
        // 終端済みの試行IDも保持されるので、セッションごとに異なるIDを使う。
        String sessionKey = sessionZone.startsWith("-") ? "1" : "2";
        UUID older = UUID.fromString("80000000-0000-7000-8000-0000000000" + sessionKey + "1");
        UUID firstAtCutoff = UUID.fromString("00000000-0000-7000-8000-0000000000" + sessionKey + "1");
        UUID secondAtCutoff = UUID.fromString("80000000-0000-7000-8000-0000000000" + sessionKey + "2");
        UUID newer = UUID.fromString("00000000-0000-7000-8000-0000000000" + sessionKey + "2");
        var candidates = List.of(older, firstAtCutoff, secondAtCutoff, newer);
        for (UUID id : candidates) {
            journal.begin(OperationKey.cleanup(createExecutionId(), 111, 1), id);
        }
        setTouchedAt(older, cutoff.minusNanos(1_000));
        setTouchedAt(firstAtCutoff, cutoff);
        setTouchedAt(secondAtCutoff, cutoff);
        setTouchedAt(newer, cutoff.plusNanos(1_000));

        try {
            tx().executeWithoutResult(status -> {
                String originalZone = jdbc.queryForObject("SELECT @@session.time_zone", String.class);
                jdbc.update("SET SESSION time_zone = ?", sessionZone);
                try {
                    assertThat(entityManager.createNativeQuery("SELECT @@session.time_zone").getSingleResult())
                            .isEqualTo(sessionZone);
                    // 試験用に同一接続を使う。実際のREQUIRES_NEWは別の回復試験で検証する。
                    ShiftBudgetPublicationOperationJournal target = AopTestUtils.getUltimateTargetObject(journal);
                    var page1 = target.findStaleOpenAfter(cutoff, null, 2);
                    assertThat(page1).extracting(ShiftBudgetPublicationOperationJournal.Attempt::id)
                            .containsExactly(older, firstAtCutoff);
                    var cursor = new StaleCursor(page1.getLast().touchedAt(), page1.getLast().id());
                    assertThat(cursor.touchedAt()).isEqualTo(cutoff);
                    assertThat(target.findStaleOpenAfter(cutoff, cursor, 2))
                            .extracting(ShiftBudgetPublicationOperationJournal.Attempt::id)
                            .containsExactly(secondAtCutoff);
                    assertThat(target.abort(older).state()).isEqualTo(ABORTED);
                    var released = target.markReleased(older);
                    Long releaseMicros = jdbc.queryForObject("""
                            SELECT TIMESTAMPDIFF(MICROSECOND, CAST('1970-01-01 00:00:00' AS DATETIME(6)), released_at)
                              FROM shift_budget_publication_operations WHERE id = UUID_TO_BIN(?)
                            """, Long.class, older.toString());
                    assertThat(released.releasedAt()).isEqualTo(
                            Instant.EPOCH.plus(releaseMicros, ChronoUnit.MICROS));
                } finally {
                    jdbc.update("SET SESSION time_zone = ?", originalZone);
                }
            });
        } finally {
            candidates.forEach(journal::abort);
            candidates.forEach(journal::markReleased);
        }
    }

    @Test
    void abortIfStaleDoesNotAbortAfterTheCandidateAcquiresItsGrant() {
        Instant cutoff = recoveryCutoff();
        var key = OperationKey.cleanup(createExecutionId(), 109, 1);
        UUID attempt = UuidV7.generate();
        journal.begin(key, attempt);
        setTouchedAt(attempt, cutoff);
        assertThat(journal.findStaleOpen(cutoff, 100)).anyMatch(row -> row.id().equals(attempt));

        journal.markGranted(attempt);

        assertThat(journal.abortIfStale(attempt, cutoff).state()).isEqualTo(GRANTED);
        assertThat(journal.findStaleOpen(cutoff, 100)).noneMatch(row -> row.id().equals(attempt));
    }

    @Test
    void duplicateBeginAndGrantDoNotKeepAnAbandonedAttemptAlive() {
        Instant cutoff = recoveryCutoff();
        var key = OperationKey.cleanup(createExecutionId(), 110, 1);
        UUID attempt = UuidV7.generate();
        journal.begin(key, attempt);
        setTouchedAt(attempt, cutoff);
        journal.begin(key, UuidV7.generate());
        assertThat(journal.findStaleOpen(cutoff, 100)).anyMatch(row -> row.id().equals(attempt));

        journal.markGranted(attempt);
        setTouchedAt(attempt, cutoff);
        journal.markGranted(attempt);
        assertThat(journal.findStaleOpen(cutoff, 100)).anyMatch(row -> row.id().equals(attempt));
        assertThat(journal.abortIfStale(attempt, cutoff).state()).isEqualTo(ABORTED);
    }

    @Test
    void abortIfStaleReReadsTheCommittedOutcomeWhileTheBudgetMutationHoldsTheAttempt() throws Exception {
        Instant cutoff = recoveryCutoff();
        var key = OperationKey.cleanup(createExecutionId(), 105, 1);
        UUID attempt = UuidV7.generate();
        journal.begin(key, attempt);
        journal.markGranted(attempt);
        setTouchedAt(attempt, cutoff);
        var writeAcquired = new CountDownLatch(1);
        var releaseWrite = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var commit = executor.submit(() -> tx().execute(status ->
                    journal.completeInCurrentTransaction(attempt, () -> {
                        write(attempt, 22);
                        writeAcquired.countDown();
                        await(releaseWrite);
                        return JsonNodeFactory.instance.objectNode().put("count", 1);
                    })));
            try {
                await(writeAcquired);
                var abort = executor.submit(() -> journal.abortIfStale(attempt, cutoff));
                // 予算側がロックを保持する間、別トランザクションから確定を観測できない。
                assertThat(journal.find(attempt).orElseThrow().state()).isEqualTo(GRANTED);
                releaseWrite.countDown();
                assertThat(abort.get(10, TimeUnit.SECONDS).state()).isEqualTo(COMMITTED);
                assertThat(commit.get(10, TimeUnit.SECONDS).state()).isEqualTo(COMMITTED);
                assertThat(writes(attempt)).isOne();
            } finally {
                releaseWrite.countDown();
            }
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError(ex);
        }
    }

    private TransactionTemplate tx() {
        var tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return tx;
    }

    private Instant recoveryCutoff() {
        return jdbc.queryForObject("SELECT UTC_TIMESTAMP(6) - INTERVAL 1 DAY", LocalDateTime.class)
                .toInstant(ZoneOffset.UTC);
    }

    private void setTouchedAt(UUID id, Instant touchedAt) {
        jdbc.update("UPDATE shift_budget_publication_operations SET touched_at = ? WHERE id = UUID_TO_BIN(?)",
                LocalDateTime.ofInstant(touchedAt, ZoneOffset.UTC), id.toString());
    }

    private void write(UUID id, long amount) {
        jdbc.update("INSERT INTO it_sb_publication_write (id, amount) VALUES (?, ?)", id.toString(), amount);
    }

    private int writes(UUID id) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM it_sb_publication_write WHERE id = ?", Integer.class, id.toString());
    }
}
