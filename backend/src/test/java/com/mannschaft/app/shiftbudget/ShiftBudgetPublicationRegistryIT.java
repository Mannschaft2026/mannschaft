package com.mannschaft.app.shiftbudget;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.DomainEventPublisher;
import com.mannschaft.app.common.event.ModuleEventListener;
import com.mannschaft.app.moduleevent.ModuleEventMySqlTest;
import com.mannschaft.app.shift.api.ShiftBudgetPublicationRequestedEvent;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.modulith.events.IncompleteEventPublications;
import org.springframework.modulith.events.core.TargetEventPublication;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** シフト・予算の確実配信契約を、本番Registryと実MySQLの保存・再配信で確かめる。 */
@ModuleEventMySqlTest
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
public class ShiftBudgetPublicationRegistryIT extends AbstractMySqlIntegrationTest {

    private static final String LISTENER_ID = "shiftbudget-publication-request-it";
    private static final long SCHEDULE_ID = 81720L;
    private static final long TEAM_ID = 81721L;
    private static final long GENERATION = 41;
    private static final Long ACTOR = 81722L;
    private static final Instant OCCURRED_AT = Instant.parse("2026-12-08T04:12:11.123456Z");
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final String OWNED_DELIVERY = """
            p.listener_id = ? AND JSON_UNQUOTE(JSON_EXTRACT(p.serialized_event, '$.executionId')) = ?
            """;

    @PersistenceContext private EntityManager entityManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private DomainEventPublisher publisher;
    @Autowired private IncompleteEventPublications replay;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private Listener listener;
    @Autowired @Qualifier("module-event-pool") private ThreadPoolTaskExecutor executor;

    private final List<UUID> executions = new ArrayList<>();

    @AfterEach
    void 自分の試験行だけを片付ける() {
        awaitWorkerIdle();
        for (UUID execution : executions) {
            jdbc.update("""
                    DELETE a FROM event_publication_attempts a JOIN event_publication p ON p.id = a.publication_id
                    WHERE
                    """ + OWNED_DELIVERY, LISTENER_ID, execution.toString());
            jdbc.update("DELETE p FROM event_publication p WHERE " + OWNED_DELIVERY, LISTENER_ID, execution.toString());
            listener.remove(execution);
        }
    }

    @Test
    void 発行トランザクションを戻すと本表と補助行と購読が残らない() {
        var fixture = fixture(GENERATION, ACTOR);

        byte[] publicationId = new TransactionTemplate(transactions).execute(status -> {
            byte[] id = publishInCurrentTransaction(fixture.event());
            assertThat(attemptStatus(id)).containsExactly("IN_PROGRESS");
            assertThat(fixture.probe().deliveries).isEmpty();
            status.setRollbackOnly();
            return id;
        });

        awaitWorkerIdle();
        assertThat(publicationCount(publicationId)).isZero();
        assertThat(attemptStatus(publicationId)).isEmpty();
        assertThat(fixture.probe().deliveries).isEmpty();
    }

    @Test
    void 購読失敗後に公式再配信しても固定実行IDと公開世代と発生時刻を保持する() throws Exception {
        var fixture = fixture(GENERATION, ACTOR);
        byte[] publicationId = publish(fixture);
        awaitPending(publicationId);

        var payload = objectMapper.readTree(jdbc.queryForObject(
                "SELECT serialized_event FROM event_publication WHERE id = ?", String.class, publicationId));
        var names = new ArrayList<String>();
        payload.fieldNames().forEachRemaining(names::add);
        assertThat(names).containsExactlyInAnyOrder(
                "executionId", "scheduleId", "teamId", "publicationGenerationId", "triggeredByUserId", "occurredAt");
        assertThat(payload.path("executionId").asText()).isEqualTo(fixture.execution().toString());
        assertThat(payload.path("occurredAt").textValue()).isEqualTo(OCCURRED_AT.toString());
        assertThat(fixture.probe().deliveries).hasSize(1);
        var initial = fixture.probe().deliveries.getFirst();
        assertThat(initial.transactionActive()).isFalse();
        assertThat(initial.threadName()).startsWith("module-event-");

        age(publicationId);
        replay(fixture);

        await().atMost(TIMEOUT).untilAsserted(() -> {
            assertThat(fixture.probe().deliveries).hasSize(2);
            assertThat(attemptStatus(publicationId)).containsExactly("PENDING");
            assertThat(retryCount(publicationId)).isEqualTo(1);
        });
        awaitWorkerIdle();
        var retried = fixture.probe().deliveries.get(1);
        assertThat(retried.event()).isNotSameAs(initial.event());
        assertThat(retried.event()).isEqualTo(new ShiftBudgetPublicationRequestedEvent(
                fixture.execution(), SCHEDULE_ID, TEAM_ID, GENERATION, ACTOR, OCCURRED_AT));
        assertThat(retried.event().executionId()).isEqualTo(fixture.execution());
        assertThat(retried.event().publicationGenerationId()).isEqualTo(GENERATION);
        assertThat(retried.event().occurredAtInstant()).isEqualTo(OCCURRED_AT);
        assertThat(payload.path("publicationGenerationId").asLong()).isEqualTo(GENERATION);
        assertThat(retried.transactionActive()).isFalse();

        fixture.probe().fail = false;
        replay(fixture);
        await().atMost(TIMEOUT).untilAsserted(() -> {
            assertThat(fixture.probe().deliveries).hasSize(3);
            assertThat(publicationCount(publicationId)).isZero();
            assertThat(attemptStatus(publicationId)).isEmpty();
        });
        assertThat(fixture.probe().deliveries.get(2).event()).isEqualTo(retried.event());
    }

    @Test
    void 同じ親の別世代と同世代の別実行を置き換えず区別する() {
        var first = fixture(GENERATION, ACTOR);
        var nextGeneration = fixture(GENERATION + 1, null);
        var separateExecution = fixture(GENERATION, null);
        List<Fixture> fixtures = List.of(first, nextGeneration, separateExecution);
        List<byte[]> ids = fixtures.stream().map(this::publish).toList();
        ids.forEach(this::awaitPending);
        ids.forEach(this::age);

        nextGeneration.probe().fail = false;
        replay(nextGeneration);

        await().atMost(TIMEOUT).untilAsserted(() -> {
            assertThat(nextGeneration.probe().deliveries).hasSize(2);
            assertThat(publicationCount(ids.get(1))).isZero();
            assertThat(attemptStatus(ids.get(1))).isEmpty();
        });
        var replayed = nextGeneration.probe().deliveries.get(1).event();
        assertThat(replayed.executionId()).isEqualTo(nextGeneration.execution());
        assertThat(replayed.publicationGenerationId()).isEqualTo(GENERATION + 1);
        assertThat(replayed.triggeredByUserId()).isNull();
        assertThat(publicationCount(ids.get(0))).isOne();
        assertThat(publicationCount(ids.get(2))).isOne();
        assertThat(first.probe().deliveries).hasSize(1);
        assertThat(separateExecution.probe().deliveries).hasSize(1);
        assertThat(first.probe().deliveries.getFirst().event().executionId()).isEqualTo(first.execution());
        assertThat(separateExecution.probe().deliveries.getFirst().event().executionId())
                .isEqualTo(separateExecution.execution()).isNotEqualTo(first.execution());
        assertThat(first.probe().deliveries.getFirst().event().publicationGenerationId()).isEqualTo(GENERATION);
        assertThat(separateExecution.probe().deliveries.getFirst().event().publicationGenerationId())
                .isEqualTo(GENERATION);

        separateExecution.probe().fail = false;
        replay(separateExecution);

        await().atMost(TIMEOUT).untilAsserted(() -> {
            assertThat(separateExecution.probe().deliveries).hasSize(2);
            assertThat(publicationCount(ids.get(2))).isZero();
            assertThat(attemptStatus(ids.get(2))).isEmpty();
        });
        assertThat(separateExecution.probe().deliveries.get(1).event().executionId())
                .isEqualTo(separateExecution.execution());
        assertThat(first.probe().deliveries).hasSize(1);
        assertThat(publicationCount(ids.get(0))).isOne();
    }

    private Fixture fixture(long generation, Long actor) {
        UUID execution = UUID.randomUUID();
        executions.add(execution);
        return new Fixture(execution, listener.register(execution), new ShiftBudgetPublicationRequestedEvent(
                execution, SCHEDULE_ID, TEAM_ID, generation, actor, OCCURRED_AT));
    }

    private byte[] publish(Fixture fixture) {
        return new TransactionTemplate(transactions).execute(status -> publishInCurrentTransaction(fixture.event()));
    }

    private byte[] publishInCurrentTransaction(ShiftBudgetPublicationRequestedEvent event) {
        publisher.publish(event);
        entityManager.flush();
        return jdbc.queryForObject("SELECT p.id FROM event_publication p WHERE " + OWNED_DELIVERY,
                byte[].class, LISTENER_ID, event.executionId().toString());
    }

    private void replay(Fixture fixture) {
        replay.resubmitIncompletePublications(publication ->
                publication instanceof TargetEventPublication target
                        && LISTENER_ID.equals(target.getTargetIdentifier().getValue())
                        && publication.getEvent() instanceof ShiftBudgetPublicationRequestedEvent event
                        && event.executionId().equals(fixture.execution()));
    }

    private void awaitPending(byte[] publicationId) {
        await().atMost(TIMEOUT).untilAsserted(() -> {
            assertThat(publicationCount(publicationId)).isOne();
            assertThat(attemptStatus(publicationId)).containsExactly("PENDING");
        });
        awaitWorkerIdle();
    }

    private void awaitWorkerIdle() {
        var pool = executor.getThreadPoolExecutor();
        await().atMost(TIMEOUT).until(() -> pool.getActiveCount() == 0 && pool.getQueue().isEmpty()
                && pool.getCompletedTaskCount() == pool.getTaskCount());
    }

    private void age(byte[] publicationId) {
        // 本番の5分cutoffを待たず、自分の本表の時刻だけを過去へ置く。payloadや補助行は変えない。
        assertThat(jdbc.update("""
                UPDATE event_publication SET publication_date = UTC_TIMESTAMP(6) - INTERVAL 10 MINUTE
                WHERE id = ? AND listener_id = ?
                """, publicationId, LISTENER_ID)).isOne();
    }

    private long publicationCount(byte[] publicationId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM event_publication WHERE id = ?", Long.class, publicationId);
    }

    private List<String> attemptStatus(byte[] publicationId) {
        return jdbc.queryForList(
                "SELECT status FROM event_publication_attempts WHERE publication_id = ?", String.class, publicationId);
    }

    private int retryCount(byte[] publicationId) {
        return jdbc.queryForObject(
                "SELECT retry_count FROM event_publication_attempts WHERE publication_id = ?", Integer.class, publicationId);
    }

    private record Fixture(UUID execution, Probe probe, ShiftBudgetPublicationRequestedEvent event) { }

    private record Delivery(ShiftBudgetPublicationRequestedEvent event, boolean transactionActive, String threadName) { }

    private static class Probe {
        final List<Delivery> deliveries = new CopyOnWriteArrayList<>();
        volatile boolean fail = true;
    }

    /** 観測用購読者。業務処理や本番Registryの置き換えはしない。 */
    public static class Listener {
        private final ConcurrentMap<UUID, Probe> probes = new ConcurrentHashMap<>();

        public Probe register(UUID execution) {
            var probe = new Probe();
            if (probes.putIfAbsent(execution, probe) != null) {
                throw new IllegalStateException("同じ試練実行IDは再登録できません");
            }
            return probe;
        }

        public void remove(UUID execution) {
            probes.remove(execution);
        }

        @ModuleEventListener(id = LISTENER_ID)
        public void receive(ShiftBudgetPublicationRequestedEvent event) {
            Probe probe = probes.get(event.executionId());
            if (probe == null) {
                // 共有構成で動く別試験の公開要求には観測検体を作らない。
                return;
            }
            probe.deliveries.add(new Delivery(event, TransactionSynchronizationManager.isActualTransactionActive(),
                    Thread.currentThread().getName()));
            if (probe.fail) {
                throw new IllegalStateException("確実配信再送の試練用購読失敗");
            }
        }
    }
}
