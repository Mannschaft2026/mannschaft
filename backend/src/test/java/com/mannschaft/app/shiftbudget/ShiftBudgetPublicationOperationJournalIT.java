package com.mannschaft.app.shiftbudget;

import static com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.State.ABORTED;
import static com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.State.COMMITTED;
import static com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.State.GRANTED;
import static com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.State.PENDING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.mannschaft.app.common.UuidV7;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.OperationKey;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ShiftBudgetPublicationOperationJournalIT extends AbstractMySqlIntegrationTest {

    @Autowired ShiftBudgetPublicationOperationJournal journal;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;

    @BeforeAll
    static void createJournal(@Autowired DataSource dataSource, @Autowired JdbcTemplate jdbc) {
        new ResourceDatabasePopulator(new ClassPathResource(
                "db/migration/V288.20261208044533__create_shift_budget_publication_operations.sql")).execute(dataSource);
        jdbc.execute("CREATE TABLE it_sb_publication_write (id VARCHAR(36) PRIMARY KEY, amount BIGINT NOT NULL)");
    }

    @AfterAll
    static void dropJournal(@Autowired DataSource dataSource, @Autowired JdbcTemplate jdbc) {
        jdbc.execute("DROP TABLE it_sb_publication_write");
        new ResourceDatabasePopulator(new ClassPathResource(
                "db/rollback/V288.20261208044533_rollback.sql")).execute(dataSource);
    }

    @Test
    void requiresDurableCleanupAndReplaysCommittedResultWithoutReapplyingBudgetWrite() {
        UUID execution = UuidV7.generate();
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
        var replay = OperationKey.cleanup(UuidV7.generate(), 101, 0);
        assertThat(journal.begin(replay, UuidV7.generate()).state()).isEqualTo(PENDING);
    }

    @Test
    void abortedAttemptCannotWriteAfterAnotherAttemptAcquiresTheSameKey() {
        var key = OperationKey.cleanup(UuidV7.generate(), 102, 5);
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
        var key = OperationKey.cleanup(UuidV7.generate(), 103, 1);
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
        var key = OperationKey.cleanup(UuidV7.generate(), 104, 1);
        UUID first = UuidV7.generate();
        UUID second = UuidV7.generate();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = executor.submit(() -> journal.begin(key, first));
            var b = executor.submit(() -> journal.begin(key, second));
            assertThat(a.get(10, TimeUnit.SECONDS).id()).isEqualTo(b.get(10, TimeUnit.SECONDS).id());
        }
    }

    @Test
    void abortReReadsTheCommittedOutcomeWhileTheBudgetMutationHoldsTheAttempt() throws Exception {
        var key = OperationKey.cleanup(UuidV7.generate(), 105, 1);
        UUID attempt = UuidV7.generate();
        journal.begin(key, attempt);
        journal.markGranted(attempt);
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
                var abort = executor.submit(() -> journal.abort(attempt));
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

    private void write(UUID id, long amount) {
        jdbc.update("INSERT INTO it_sb_publication_write (id, amount) VALUES (?, ?)", id.toString(), amount);
    }

    private int writes(UUID id) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM it_sb_publication_write WHERE id = ?", Integer.class, id.toString());
    }
}
