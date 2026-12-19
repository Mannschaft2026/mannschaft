package com.mannschaft.app.shiftbudget;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.mannschaft.app.common.UuidV7;
import com.mannschaft.app.shift.api.ShiftPublicationReservationApi;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationCoordinator;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.Completion;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.Erasure;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.OperationKey;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.State;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import static com.mannschaft.app.shift.api.ShiftPublicationReservationApi.ReservationState.ACTIVE;
import static com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationCoordinator.Status.BUSY;
import static com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationCoordinator.Status.COMMITTED;
import static com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationCoordinator.Status.UNAVAILABLE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

/** 予算台帳とシフト予約を実MySQLで接続し、境界ごとの障害と並行更新を検証する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ShiftBudgetPublicationCoordinatorIT extends AbstractMySqlIntegrationTest {
    private static final long GENERATION = 3;
    private static final JsonNode BUDGET_RESULT = JsonNodeFactory.instance.objectNode().put("amount", 17);

    @Autowired private JdbcTemplate jdbc;
    @Autowired private ShiftBudgetPublicationOperationJournal journal;
    @Autowired private ShiftPublicationReservationApi reservations;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private ShiftBudgetPublicationCoordinator coordinator;

    private final List<Long> schedules = new ArrayList<>();

    @BeforeAll
    static void installTestSchema(@Autowired DataSource dataSource, @Autowired JdbcTemplate jdbc) {
        // 共通MySQL基底ではFlyway無効。同じ基底の予約試練が先に実DDLを適用していれば再利用する。
        Integer hasReservationConstraint = jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.table_constraints
                WHERE constraint_schema = DATABASE() AND table_name = 'shift_publication_reservations'
                  AND constraint_name = 'uq_shift_publication_reservations_active_schedule_id'
                """, Integer.class);
        if (Integer.valueOf(0).equals(hasReservationConstraint)) {
            // Hibernateが空の試験専用表を作る版では、制約付きの実DDLで検証する。
            Integer tablePresent = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM information_schema.tables
                    WHERE table_schema = DATABASE() AND table_name = 'shift_publication_reservations'
                    """, Integer.class);
            if (Integer.valueOf(1).equals(tablePresent)) {
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM shift_publication_reservations", Integer.class))
                        .isZero();
                jdbc.execute("DROP TABLE shift_publication_reservations");
            }
            applyMigration(dataSource, "V290.20261208044200__create_shift_publication_reservations.sql");
        }
        applyMigration(dataSource, "V304.20261208044533__create_shift_budget_publication_operations.sql");
        jdbc.execute("CREATE TABLE it_4308_coordinator_budget (schedule_id BIGINT NOT NULL, amount BIGINT NOT NULL)");
    }

    @AfterEach
    void removeFixtures() {
        for (long schedule : schedules) {
            jdbc.update("DELETE FROM it_4308_coordinator_budget WHERE schedule_id = ?", schedule);
            jdbc.update("DELETE FROM shift_budget_publication_operations WHERE shift_schedule_id = ?", schedule);
            jdbc.update("DELETE FROM shift_budget_publication_executions WHERE shift_schedule_id = ?", schedule);
            jdbc.update("DELETE FROM shift_publication_reservations WHERE shift_schedule_id = ?", schedule);
            jdbc.update("DELETE FROM shift_schedules WHERE id = ?", schedule);
        }
    }

    @Test
    void 回復候補が解放され実行終端後に消去された場合は失敗にしない() {
        var cleanup = publishedOperation();
        assertThat(coordinator.execute(cleanup, () -> record(cleanup.scheduleId())).status()).isEqualTo(COMMITTED);
        long withdrawn = 83001;
        var key = OperationKey.record(cleanup.executionId(), cleanup.scheduleId(), cleanup.generation(), 82001, withdrawn);
        var lossy = spy(reservations);
        doThrow(new IllegalStateException("解放要求が未配送"))
                .when(lossy).close(eq(key.scheduleId()), eq(key.generation()), any(), any());
        assertThatIllegalStateException().isThrownBy(() -> coordinatorWith(lossy)
                .execute(key, () -> record(key.scheduleId()))).withMessage("解放要求が未配送");
        UUID candidate = journal.findUnreleased(100).stream().filter(row -> row.key().equals(key))
                .findFirst().orElseThrow().id();

        var racingJournal = mock(ShiftBudgetPublicationOperationJournal.class, delegatesTo(journal));
        doAnswer(invocation -> {
            assertThat(coordinator.execute(key, () -> {
                throw new AssertionError("確定済みの予算を書き込もうとした");
            }).status()).isEqualTo(COMMITTED);
            assertThat(coordinator.tryFinishExecution(key.execution(), Completion.SUCCEEDED)).isTrue();
            assertThat(journal.eraseWithdrawnUserOperations(withdrawn)).isEqualTo(new Erasure(1, false));
            return journal.readForRecovery(candidate);
        }).when(racingJournal).readForRecovery(candidate);

        var recovering = new ShiftBudgetPublicationCoordinator(racingJournal, reservations, transactionManager);
        assertThat(recovering.recoverPage(Instant.now(), 100).failures()).isEmpty();
        assertThat(journal.find(candidate)).isEmpty();
        assertThat(coordinator.findExecutionCompletion(key.execution())).contains(Completion.SUCCEEDED);
        assertThat(writes(key.scheduleId())).isEqualTo(2);
    }

    @AfterAll
    static void removeTestSchema(@Autowired DataSource dataSource, @Autowired JdbcTemplate jdbc) {
        jdbc.execute("DROP TABLE it_4308_coordinator_budget");
        new ResourceDatabasePopulator(new ClassPathResource(
                "db/rollback/V304.20261208044533_rollback.sql")).execute(dataSource);
    }

    @Test
    void 予約応答を失っても同じ試行を取得して一度だけ確定する() {
        var key = publishedOperation();
        var lossy = spy(reservations);
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(invocation.callRealMethod()).isEqualTo(ACTIVE);
            throw new IllegalStateException("予約応答を喪失");
        }).when(lossy).reserve(eq(key.scheduleId()), eq(key.generation()), any());
        var crashing = coordinatorWith(lossy);

        assertThatIllegalStateException().isThrownBy(() -> crashing.execute(key, () -> record(key.scheduleId())))
                .withMessage("予約応答を喪失");
        var pending = journal.findOpen(100).stream().filter(row -> row.key().equals(key)).findFirst().orElseThrow();
        assertThat(pending.state()).isEqualTo(State.PENDING);
        assertThat(writes(key.scheduleId())).isZero();
        assertThat(reservations.reserve(key.scheduleId(), key.generation(), pending.id())).isEqualTo(ACTIVE);

        var recovered = coordinator.execute(key, () -> record(key.scheduleId()));
        assertThat(recovered.status()).isEqualTo(COMMITTED);
        assertThat(recovered.result()).isEqualTo(BUDGET_RESULT);
        assertThat(journal.find(pending.id()).orElseThrow().releasedAt()).isNotNull();
        assertThat(writes(key.scheduleId())).isOne();
    }

    @Test
    void 予算確定の後に解放応答を失っても再書込みせず結果を再読込する() {
        var key = publishedOperation();
        var lossy = spy(reservations);
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            invocation.callRealMethod();
            throw new IllegalStateException("解放応答を喪失");
        }).when(lossy).close(eq(key.scheduleId()), eq(key.generation()), any(), any());
        var crashing = coordinatorWith(lossy);

        assertThatIllegalStateException().isThrownBy(() -> crashing.execute(key, () -> record(key.scheduleId())))
                .withMessage("解放応答を喪失");
        var committed = journal.findUnreleased(100).stream().filter(row -> row.key().equals(key)).findFirst().orElseThrow();
        assertThat(committed.state()).isEqualTo(State.COMMITTED);
        assertThat(committed.result()).isEqualTo(BUDGET_RESULT);
        assertThat(writes(key.scheduleId())).isOne();

        var replay = coordinator.execute(key, () -> {
            throw new AssertionError("確定済みの予算を書き込もうとした");
        });

        assertThat(replay.status()).isEqualTo(COMMITTED);
        assertThat(replay.result()).isEqualTo(BUDGET_RESULT);
        assertThat(journal.find(committed.id()).orElseThrow().releasedAt()).isNotNull();
        assertThat(writes(key.scheduleId())).isOne();
    }

    @Test
    void 予算確定後に解放呼出しが届かなければ台帳から回復する() {
        var key = publishedOperation();
        var lossy = spy(reservations);
        doThrow(new IllegalStateException("解放要求が未配送"))
                .when(lossy).close(eq(key.scheduleId()), eq(key.generation()), any(), any());

        assertThatIllegalStateException().isThrownBy(() -> coordinatorWith(lossy)
                .execute(key, () -> record(key.scheduleId()))).withMessage("解放要求が未配送");
        var committed = journal.findUnreleased(100).stream().filter(row -> row.key().equals(key)).findFirst().orElseThrow();
        assertThat(reservations.reserve(key.scheduleId(), key.generation(), committed.id())).isEqualTo(ACTIVE);

        coordinator.recover(Instant.now().minusSeconds(30), 100);

        assertThat(journal.find(committed.id()).orElseThrow().releasedAt()).isNotNull();
        assertThat(reservations.reserve(key.scheduleId(), key.generation(), committed.id()))
                .isEqualTo(ShiftPublicationReservationApi.ReservationState.COMMITTED);
        assertThat(writes(key.scheduleId())).isOne();
    }

    @Test
    void 一つの解放が失敗しても別の予約を回復して失敗を呼出元に返す() {
        var first = publishedOperation();
        var second = publishedOperation();
        var lost = spy(reservations);
        doThrow(new IllegalStateException("解放要求が未配送")).when(lost).close(any(), anyLong(), any(), any());
        var crashing = coordinatorWith(lost);
        assertThatIllegalStateException()
                .isThrownBy(() -> crashing.execute(first, () -> record(first.scheduleId())));
        assertThatIllegalStateException()
                .isThrownBy(() -> crashing.execute(second, () -> record(second.scheduleId())));
        var firstOnlyLost = spy(reservations);
        doThrow(new IllegalStateException("最初の予約に限って応答不可"))
                .when(firstOnlyLost).close(eq(first.scheduleId()), eq(first.generation()), any(), any());

        assertThatIllegalStateException()
                .isThrownBy(() -> coordinatorWith(firstOnlyLost).recover(Instant.now().minusSeconds(30), 100))
                .withMessageContaining("予約回復に失敗");

        assertThat(activeReservations(first.scheduleId())).isOne();
        assertThat(activeReservations(second.scheduleId())).isZero();
        assertThat(journal.findUnreleased(100)).anyMatch(row -> row.key().equals(first));
        assertThat(journal.findUnreleased(100)).noneMatch(row -> row.key().equals(second));
    }

    @Test
    void 終端の先頭が解放できなくても次ページへ進み失敗も報告する() {
        var first = publishedOperation();
        var second = publishedOperation();
        var third = publishedOperation();
        UUID firstId = parked(first, 1);
        UUID secondId = parked(second, 2);
        UUID thirdId = parked(third, 3);
        journal.abort(firstId);
        journal.abort(secondId);
        journal.abort(thirdId);
        var faulty = spy(reservations);
        doThrow(new IllegalStateException("先頭の解放だけ失敗"))
                .when(faulty).close(eq(first.scheduleId()), eq(first.generation()), eq(firstId), any());
        var sweeper = coordinatorWith(faulty);

        var page1 = sweeper.recoverPage(Instant.now().minusSeconds(30), 1);
        assertThat(page1.failures()).singleElement().satisfies(failure ->
                assertThat(failure).hasMessageContaining(firstId.toString()).hasRootCauseMessage("先頭の解放だけ失敗"));
        assertThat(activeReservations(first.scheduleId())).isOne();
        assertThat(activeReservations(second.scheduleId())).isOne();
        assertThat(activeReservations(third.scheduleId())).isOne();

        var page2 = sweeper.recoverPage(page1.next().orElseThrow(), 1);
        assertThat(page2.failures()).isEmpty();
        assertThat(activeReservations(second.scheduleId())).isZero();
        assertThat(activeReservations(third.scheduleId())).isOne();

        var page3 = sweeper.recoverPage(page2.next().orElseThrow(), 1);
        assertThat(page3.failures()).isEmpty();
        assertThat(activeReservations(third.scheduleId())).isZero();
        assertThat(sweeper.recoverPage(page3.next().orElseThrow(), 1).next()).isEmpty();
        assertThat(journal.findUnreleased(100)).extracting(row -> row.id()).containsExactly(firstId);
    }

    @Test
    void 同時刻の中止候補は先頭が失敗しても試行IDで次ページを選ぶ() {
        var first = publishedOperation();
        var second = publishedOperation();
        var third = publishedOperation();
        UUID firstId = parked(first, 1);
        UUID secondId = parked(second, 2);
        UUID thirdId = parked(third, 3);
        age(firstId.toString());
        age(secondId.toString());
        // 同じ周回のcutoffより新しいため、次ページでも走査しない。
        Instant cutoff = Instant.parse("2000-01-01T00:00:00Z");
        var faultedJournal = mock(ShiftBudgetPublicationOperationJournal.class, delegatesTo(journal));
        doThrow(new IllegalStateException("予算の先頭行だけ失敗"))
                .when(faultedJournal).abortIfStale(firstId, cutoff);
        var sweeper = new ShiftBudgetPublicationCoordinator(faultedJournal, reservations, transactionManager);

        var page1 = sweeper.recoverPage(cutoff, 1);
        assertThat(page1.failures()).singleElement().satisfies(failure ->
                assertThat(failure).hasMessageContaining(firstId.toString()).hasRootCauseMessage("予算の先頭行だけ失敗"));
        assertThat(journal.find(secondId).orElseThrow().state()).isEqualTo(State.PENDING);

        var page2 = sweeper.recoverPage(page1.next().orElseThrow(), 1);
        assertThat(page2.failures()).isEmpty();
        assertThat(journal.find(secondId).orElseThrow().state()).isEqualTo(State.ABORTED);
        assertThat(journal.find(secondId).orElseThrow().releasedAt()).isNotNull();
        assertThat(journal.find(firstId).orElseThrow().state()).isEqualTo(State.PENDING);
        assertThat(journal.find(thirdId).orElseThrow().state()).isEqualTo(State.PENDING);
        assertThat(activeReservations(first.scheduleId())).isOne();
        assertThat(activeReservations(second.scheduleId())).isZero();
        assertThat(activeReservations(third.scheduleId())).isOne();
        assertThat(sweeper.recoverPage(page2.next().orElseThrow(), 1).next()).isEmpty();
    }

    @Test
    void 候補を取得した後に予約を取得した試行は回復で中止も解放もしない() {
        var first = publishedOperation();
        var second = publishedOperation();
        UUID firstId = parked(first, 1);
        UUID secondId = parked(second, 2);
        age(firstId.toString());
        age(secondId.toString());
        var refreshing = spy(reservations);
        doAnswer(invocation -> {
            assertThat(journal.markGranted(secondId).state()).isEqualTo(State.GRANTED);
            return invocation.callRealMethod();
        }).when(refreshing).close(eq(first.scheduleId()), eq(first.generation()), eq(firstId), any());

        var result = coordinatorWith(refreshing).recoverPage(Instant.parse("2000-01-01T00:00:00Z"), 3);

        assertThat(result.failures()).isEmpty();
        assertThat(result.next()).isEmpty();
        assertThat(activeReservations(first.scheduleId())).isZero();
        assertThat(journal.find(secondId).orElseThrow().state()).isEqualTo(State.GRANTED);
        assertThat(activeReservations(second.scheduleId())).isOne();
    }

    @Test
    void シフトの解放結果が予算終端と違えば完了と記録しない() {
        var key = publishedOperation();
        var wrongResponse = spy(reservations);
        doReturn(ShiftPublicationReservationApi.ReservationState.ABORTED)
                .when(wrongResponse).close(eq(key.scheduleId()), eq(key.generation()), any(), any());

        assertThatIllegalStateException().isThrownBy(() -> coordinatorWith(wrongResponse)
                .execute(key, () -> record(key.scheduleId()))).withMessageContaining("解放を確認できません");

        assertThat(journal.findUnreleased(100))
                .anyMatch(row -> row.key().equals(key) && row.state() == State.COMMITTED);
        assertThat(activeReservations(key.scheduleId())).isOne();
        assertThat(writes(key.scheduleId())).isOne();
    }

    @Test
    void 未配送の予約要求が回復中止より遅れて届いても再開しない() {
        var key = publishedOperation();
        var delayedRequest = spy(reservations);
        doAnswer(invocation -> {
            age(invocation.getArgument(2).toString());
            coordinator.recover(Instant.parse("2000-01-01T00:00:01Z"), 100);
            return invocation.callRealMethod();
        }).when(delayedRequest).reserve(eq(key.scheduleId()), eq(key.generation()), any());

        var stopped = coordinatorWith(delayedRequest).execute(key, () -> {
            throw new AssertionError("中止済み予約の再開");
        });

        assertThat(stopped.status()).isEqualTo(BUSY);
        assertThat(activeReservations(key.scheduleId())).isZero();
        assertThat(writes(key.scheduleId())).isZero();
    }

    @Test
    void 予約取得直後に中止された実行者は復帰しても書き込まない() {
        var key = publishedOperation();
        var held = spy(reservations);
        doAnswer(invocation -> {
            assertThat(invocation.callRealMethod()).isEqualTo(ACTIVE);
            age(invocation.getArgument(2).toString());
            coordinator.recover(Instant.parse("2000-01-01T00:00:01Z"), 100);
            return ACTIVE;
        }).when(held).reserve(eq(key.scheduleId()), eq(key.generation()), any());
        var delayed = coordinatorWith(held);

        var aborted = delayed.execute(key, () -> {
            throw new AssertionError("中止された試行による予算更新");
        });

        assertThat(aborted.status()).isEqualTo(BUSY);
        assertThat(writes(key.scheduleId())).isZero();
        assertThat(activeReservations(key.scheduleId())).isZero();
        assertThat(coordinator.execute(key, () -> record(key.scheduleId())).status()).isEqualTo(COMMITTED);
        assertThat(writes(key.scheduleId())).isOne();
    }

    @Test
    void 予算書込みがロールバックされた試行を永続的に中止してから解放する() {
        var key = publishedOperation();

        assertThatIllegalStateException().isThrownBy(() -> coordinator.execute(key, () -> {
            record(key.scheduleId());
            throw new IllegalStateException("予算確定前の停止");
        })).withMessage("予算確定前の停止");

        var open = journal.findOpen(100).stream().filter(row -> row.key().equals(key)).findFirst().orElseThrow();
        assertThat(open.state()).isEqualTo(State.GRANTED);
        assertThat(writes(key.scheduleId())).isZero();
        assertThat(activeReservations(key.scheduleId())).isOne();
        age(open.id().toString());
        coordinator.recover(Instant.parse("2000-01-01T00:00:01Z"), 100);

        var stopped = journal.find(open.id()).orElseThrow();
        assertThat(stopped.state()).isEqualTo(State.ABORTED);
        assertThat(stopped.releasedAt()).isNotNull();
        assertThat(activeReservations(key.scheduleId())).isZero();
        assertThat(writes(key.scheduleId())).isZero();
    }

    @Test
    void 同じ業務キーの並行実行は確定結果を共有する() throws Exception {
        var key = publishedOperation();
        var overlapping = spy(reservations);
        var grantedResponses = new CountDownLatch(2);
        doAnswer(invocation -> {
            Object actual = invocation.callRealMethod();
            assertThat(actual).isEqualTo(ACTIVE);
            grantedResponses.countDown();
            await(grantedResponses);
            return actual;
        }).when(overlapping).reserve(eq(key.scheduleId()), eq(key.generation()), any());
        var parallel = coordinatorWith(overlapping);

        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> parallel.execute(key, () -> record(key.scheduleId())));
            var second = executor.submit(() -> parallel.execute(key, () -> record(key.scheduleId())));

            var committed = first.get(25, TimeUnit.SECONDS);
            assertThat(committed.status()).isEqualTo(COMMITTED);
            assertThat(second.get(25, TimeUnit.SECONDS)).isEqualTo(committed);
            assertThat(writes(key.scheduleId())).isOne();
        }
    }

    @Test
    void 予約要求の先着が確定と解放まで終えていれば後着は同じ結果を読む() {
        var key = publishedOperation();
        var lateReserve = spy(reservations);
        doAnswer(invocation -> {
            assertThat(coordinator.execute(key, () -> record(key.scheduleId())).status()).isEqualTo(COMMITTED);
            return invocation.callRealMethod();
        }).when(lateReserve).reserve(eq(key.scheduleId()), eq(key.generation()), any());

        var late = coordinatorWith(lateReserve).execute(key, () -> {
            throw new AssertionError("先に確定した操作の二重計上");
        });

        assertThat(late.status()).isEqualTo(COMMITTED);
        assertThat(late.result()).isEqualTo(BUDGET_RESULT);
        assertThat(writes(key.scheduleId())).isOne();
    }

    @Test
    void 予約競合は未確定のままとして同じ試行を再実行する() {
        var key = publishedOperation();
        var other = UuidV7.generate();
        assertThat(reservations.reserve(key.scheduleId(), GENERATION, other)).isEqualTo(ACTIVE);

        var busy = coordinator.execute(key, () -> {
            throw new AssertionError("予約未取得の予算更新");
        });
        assertThat(busy.status()).isEqualTo(BUSY);
        var pending = journal.findOpen(100).stream().filter(row -> row.key().equals(key)).findFirst().orElseThrow();
        assertThat(pending.state()).isEqualTo(State.PENDING);
        assertThat(writes(key.scheduleId())).isZero();

        reservations.close(key.scheduleId(), GENERATION, other, ShiftPublicationReservationApi.Outcome.ABORTED);
        assertThat(coordinator.execute(key, () -> record(key.scheduleId())).status()).isEqualTo(COMMITTED);
        assertThat(journal.find(pending.id()).orElseThrow().state()).isEqualTo(State.COMMITTED);
    }

    @Test
    void 公開変更が先に進めば旧世代は副作用を残さない() {
        var key = publishedOperation();
        jdbc.update("UPDATE shift_schedules SET publication_generation = ? WHERE id = ?", GENERATION + 1, key.scheduleId());

        var stale = coordinator.execute(key, () -> {
            throw new AssertionError("旧公開世代の予算更新");
        });

        assertThat(stale.status()).isEqualTo(UNAVAILABLE);
        assertThat(writes(key.scheduleId())).isZero();
        assertThat(activeReservations(key.scheduleId())).isZero();
        assertThat(journal.findUnreleased(100)).noneMatch(row -> row.key().equals(key));
        assertThat(journal.findOpen(100)).noneMatch(row -> row.key().equals(key));
    }

    @Test
    void 調停は既存トランザクションから呼ぶと副作用の前に拒否する() {
        var key = publishedOperation();
        var transaction = new TransactionTemplate(transactionManager);

        transaction.executeWithoutResult(status -> assertThatIllegalStateException()
                .isThrownBy(() -> coordinator.execute(key, () -> record(key.scheduleId())))
                .withMessageContaining("越境 TX 禁止"));

        assertThat(activeReservations(key.scheduleId())).isZero();
        assertThat(journal.findOpen(100)).noneMatch(row -> row.key().equals(key));
        assertThat(writes(key.scheduleId())).isZero();
    }

    private static void applyMigration(DataSource dataSource, String name) {
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/" + name)).execute(dataSource);
    }

    private ShiftBudgetPublicationCoordinator coordinatorWith(ShiftPublicationReservationApi faulted) {
        return new ShiftBudgetPublicationCoordinator(journal, faulted, transactionManager);
    }

    private OperationKey publishedOperation() {
        var generated = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement("""
                    INSERT INTO shift_schedules
                        (team_id, title, period_type, start_date, end_date, status, published_at, publication_generation,
                         version, is_reminder_sent, is_reminder_sent_48h, is_low_submission_alerted, created_at, updated_at)
                    VALUES (95, '4308 調停試練', 'WEEKLY', '2026-12-07', '2026-12-13', 'PUBLISHED', ?, ?,
                            0, FALSE, FALSE, FALSE, UTC_TIMESTAMP(), UTC_TIMESTAMP())
                    """, Statement.RETURN_GENERATED_KEYS);
            statement.setObject(1, LocalDateTime.of(2026, 12, 8, 0, 0));
            statement.setLong(2, GENERATION);
            return statement;
        }, generated);
        long schedule = generated.getKey().longValue();
        schedules.add(schedule);
        return OperationKey.cleanup(UuidV7.generate(), schedule, GENERATION);
    }

    private UUID parked(OperationKey key, int order) {
        UUID attempt = UUID.fromString("00000000-0000-7000-8000-00000000000" + order);
        journal.begin(key, attempt);
        assertThat(reservations.reserve(key.scheduleId(), key.generation(), attempt)).isEqualTo(ACTIVE);
        return attempt;
    }

    private void age(String attemptId) {
        jdbc.update("""
                UPDATE shift_budget_publication_operations SET touched_at = '2000-01-01 00:00:00'
                WHERE id = UUID_TO_BIN(?)
                """, attemptId);
    }

    private JsonNode record(long schedule) {
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
        jdbc.update("INSERT INTO it_4308_coordinator_budget (schedule_id, amount) VALUES (?, 17)", schedule);
        return BUDGET_RESULT;
    }

    private int writes(long schedule) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM it_4308_coordinator_budget WHERE schedule_id = ?", Integer.class, schedule);
    }

    private int activeReservations(long schedule) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM shift_publication_reservations WHERE active_shift_schedule_id = ?
                """, Integer.class, schedule);
    }

    private static void await(CountDownLatch ready) {
        try {
            assertThat(ready.await(20, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }
}
