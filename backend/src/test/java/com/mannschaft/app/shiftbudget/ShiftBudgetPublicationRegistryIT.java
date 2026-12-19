package com.mannschaft.app.shiftbudget;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.DomainEventPublisher;
import com.mannschaft.app.common.event.ModuleEventListener;
import com.mannschaft.app.moduleevent.ModuleEventMySqlTest;
import com.mannschaft.app.shift.api.ShiftBudgetPublicationRequestedEvent;
import com.mannschaft.app.shift.repository.ShiftHourlyRateRepository;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetConsumptionEntity;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository;
import com.mannschaft.app.shiftbudget.listener.ShiftBudgetPublicationListener;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.Completion;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.aop.framework.Advised;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.modulith.events.IncompleteEventPublications;
import org.springframework.modulith.events.core.TargetEventPublication;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import static com.mannschaft.app.shiftbudget.ShiftBudgetPublicationGenerationTestFixture.SLOT_DATE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** シフト・予算の確実配信契約を、本番Registryと実MySQLの保存・再配信で確かめる。 */
@ModuleEventMySqlTest
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
public class ShiftBudgetPublicationRegistryIT extends AbstractMySqlIntegrationTest {

    private static final String LISTENER_ID = "shiftbudget-publication-request-it";
    private static final String PRODUCTION_LISTENER_ID = "shiftbudget-publication-request";
    private static final long SCHEDULE_ID = 81720L;
    private static final long TEAM_ID = 81721L;
    private static final long GENERATION = 41;
    private static final Long ACTOR = 81722L;
    private static final Instant OCCURRED_AT = Instant.parse("2026-12-08T04:12:11.123456Z");
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final String CANCEL_AUDIT = "SHIFT_BUDGET_CONSUMPTION_CANCELLED";
    private static final String RECORD_AUDIT = "SHIFT_BUDGET_CONSUMPTION_RECORDED";
    private static final BigDecimal OLD_AMOUNT = new BigDecimal("800.00");
    private static final BigDecimal NEW_AMOUNT = new BigDecimal("1000.00");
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
    @Autowired private DataSource dataSource;
    @Autowired private UserRepository users;
    @Autowired private ShiftScheduleRepository schedules;
    @Autowired private ShiftSlotRepository slots;
    @Autowired private ShiftHourlyRateRepository rates;
    @Autowired private ShiftBudgetAllocationRepository allocations;
    @Autowired private ShiftBudgetConsumptionRepository consumptions;
    @Autowired private ShiftBudgetPublicationListener productionListener;
    @Autowired @Qualifier("module-event-pool") private ThreadPoolTaskExecutor executor;

    private final List<UUID> executions = new ArrayList<>();
    private LifecycleData lifecycle;

    @AfterEach
    void 自分の試験行だけを片付ける() {
        awaitWorkerIdle();
        for (UUID execution : executions) {
            for (String target : List.of(LISTENER_ID, PRODUCTION_LISTENER_ID)) {
                jdbc.update("""
                        DELETE a FROM event_publication_attempts a JOIN event_publication p ON p.id = a.publication_id
                        WHERE
                        """ + OWNED_DELIVERY, target, execution.toString());
                jdbc.update("DELETE p FROM event_publication p WHERE " + OWNED_DELIVERY, target, execution.toString());
            }
            jdbc.update("DELETE FROM shift_budget_publication_executions WHERE execution_id = UUID_TO_BIN(?)",
                    execution.toString());
            listener.remove(execution);
        }
        if (lifecycle != null) {
            removeLifecycleRows(lifecycle);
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

    @Test
    void 業務確定後の応答喪失を公式再配信しても消化と監査を増やさない() {
        installLifecycleSchema();
        lifecycle = createLifecycleFixture();
        UUID executionId = UUID.randomUUID();
        executions.add(executionId);
        var event = new ShiftBudgetPublicationRequestedEvent(executionId, lifecycle.scheduleId(), lifecycle.teamId(),
                GENERATION, lifecycle.userId(), OCCURRED_AT);
        var deliveries = new CopyOnWriteArrayList<Delivery>();
        var completions = new CopyOnWriteArrayList<Completion>();
        var loseFirstResponse = new AtomicBoolean(true);
        assertThat(productionListener).isInstanceOf(Advised.class);
        var advised = (Advised) productionListener;
        var responseLoss = new DefaultPointcutAdvisor((MethodInterceptor) invocation -> {
            if (!invocation.getMethod().getName().equals("receive")
                    || !(invocation.getArguments()[0] instanceof ShiftBudgetPublicationRequestedEvent delivered)
                    || !event.equals(delivered)) {
                return invocation.proceed();
            }
            deliveries.add(new Delivery(delivered, TransactionSynchronizationManager.isActualTransactionActive(),
                    Thread.currentThread().getName()));
            Object returned = invocation.proceed();
            String terminal = jdbc.queryForObject("""
                    SELECT terminal_outcome FROM shift_budget_publication_executions
                    WHERE execution_id = UUID_TO_BIN(?) AND shift_schedule_id = ? AND publication_generation = ?
                    """, String.class, executionId.toString(), event.scheduleId(), event.publicationGenerationId());
            completions.add(Completion.valueOf(terminal));
            if (loseFirstResponse.compareAndSet(true, false)) {
                throw new IllegalStateException("業務確定直後に応答を喪失する試練");
            }
            return returned;
        });
        advised.addAdvisor(responseLoss);
        try {
            byte[] publicationId = new TransactionTemplate(transactions).execute(status ->
                    publishInCurrentTransaction(event, PRODUCTION_LISTENER_ID));
            awaitPending(publicationId);
            assertThat(retryCount(publicationId)).isZero();
            assertThat(deliveries).hasSize(1);
            assertThat(completions).containsExactly(Completion.SUCCEEDED);
            assertLifecycleResult(executionId);
            List<Long> firstConsumptions = jdbc.queryForList("""
                    SELECT id FROM shift_budget_consumptions WHERE shift_id = ? ORDER BY id
                    """, Long.class, lifecycle.scheduleId());
            assertThat(firstConsumptions).hasSize(2);

            age(publicationId, PRODUCTION_LISTENER_ID);
            replay(executionId, PRODUCTION_LISTENER_ID);
            await().atMost(TIMEOUT).untilAsserted(() -> {
                assertThat(completions).containsExactly(Completion.SUCCEEDED, Completion.SUCCEEDED);
                assertThat(publicationCount(publicationId)).isZero();
                assertThat(attemptStatus(publicationId)).isEmpty();
            });
            awaitWorkerIdle();
            var initial = deliveries.getFirst();
            var repeated = deliveries.getLast();
            assertThat(deliveries).hasSize(2);
            assertThat(repeated.event()).isEqualTo(event).isNotSameAs(initial.event());
            assertThat(initial.transactionActive()).isFalse();
            assertThat(repeated.transactionActive()).isFalse();
            assertThat(jdbc.queryForList("""
                    SELECT id FROM shift_budget_consumptions WHERE shift_id = ? ORDER BY id
                    """, Long.class, lifecycle.scheduleId())).containsExactlyElementsOf(firstConsumptions);
            assertLifecycleResult(executionId);
        } finally {
            try {
                awaitWorkerIdle();
            } finally {
                assertThat(advised.removeAdvisor(responseLoss)).isTrue();
            }
        }
    }

    private void installLifecycleSchema() {
        int reservationConstraint = jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.table_constraints
                 WHERE constraint_schema = DATABASE() AND table_name = 'shift_publication_reservations'
                   AND constraint_name = 'uq_shift_publication_reservations_active_schedule_id'
                """, Integer.class);
        if (reservationConstraint == 0) {
            if (tableExists("shift_publication_reservations")) {
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM shift_publication_reservations", Long.class))
                        .isZero();
                jdbc.execute("DROP TABLE shift_publication_reservations");
            }
            apply("db/migration/V290.20261208044200__create_shift_publication_reservations.sql");
        }
        if (!tableExists("shift_budget_publication_audit_receipts")) {
            apply("db/migration/V291.20261208040000__create_shift_budget_publication_audit_receipts.sql");
        }
    }

    private LifecycleData createLifecycleFixture() {
        return new TransactionTemplate(transactions).execute(status -> {
            String nonce = UUID.randomUUID().toString().substring(0, 15);
            long organizationId = TeamOrgFixtureHelper.insertOrganization(entityManager,
                    "確実配信照合組織", "delivery-" + nonce);
            long teamId = TeamOrgFixtureHelper.insertTeam(entityManager, "確実配信照合チーム", "delivery-" + nonce);
            TeamOrgFixtureHelper.insertTeamOrgMembership(entityManager, teamId, organizationId, "ACTIVE",
                    LocalDateTime.of(2026, 6, 1, 0, 0));
            long userId = users.save(ShiftBudgetPublicationGenerationTestFixture.user(nonce, "delivery")).getId();
            var schedule = ShiftBudgetPublicationGenerationTestFixture.schedule(teamId, userId);
            schedule.publish(userId);
            schedule.setPublicationGeneration(GENERATION);
            long scheduleId = schedules.save(schedule).getId();
            long slotId = slots.save(ShiftBudgetPublicationGenerationTestFixture.slot(scheduleId, userId)).getId();
            long allocationId = allocations.save(ShiftBudgetPublicationGenerationTestFixture
                    .allocation(organizationId, teamId, userId).toBuilder().consumedAmount(OLD_AMOUNT).build()).getId();
            rates.save(ShiftBudgetPublicationGenerationTestFixture.rate(teamId, userId, new BigDecimal("125.00")));
            long oldConsumption = consumptions.save(ShiftBudgetConsumptionEntity.builder()
                    .allocationId(allocationId).shiftId(scheduleId).slotId(slotId).userId(userId)
                    .publicationGeneration(GENERATION - 1).workDate(SLOT_DATE)
                    .hourlyRateSnapshot(new BigDecimal("100.00")).hours(new BigDecimal("8.00"))
                    .currency("JPY").amount(OLD_AMOUNT).status(ShiftBudgetConsumptionStatus.PLANNED)
                    .recordedAt(SLOT_DATE.atTime(10, 0)).build()).getId();
            return new LifecycleData(scheduleId, slotId, organizationId, teamId, userId, allocationId, oldConsumption);
        });
    }

    private void assertLifecycleResult(UUID executionId) {
        var scope = lifecycle;
        assertThat(jdbc.queryForList("""
                SELECT terminal_outcome FROM shift_budget_publication_executions
                 WHERE execution_id = UUID_TO_BIN(?) AND shift_schedule_id = ? AND publication_generation = ?
                   AND finished_at IS NOT NULL AND JSON_LENGTH(planned_slot_ids) = 1
                   AND JSON_EXTRACT(planned_slot_ids, '$[0]') = ?
                """, String.class, executionId.toString(), scope.scheduleId(), GENERATION, scope.slotId()))
                .containsExactly("SUCCEEDED");
        assertThat(jdbc.query("""
                SELECT operation_kind, slot_id, user_id, state, released_at IS NOT NULL
                 FROM shift_budget_publication_operations
                 WHERE execution_id = UUID_TO_BIN(?) AND shift_schedule_id = ? AND publication_generation = ?
                 ORDER BY operation_kind
                """, (row, index) -> new OperationRow(row.getString(1), row.getLong(2), row.getLong(3),
                        row.getString(4), row.getBoolean(5)), executionId.toString(), scope.scheduleId(), GENERATION))
                .containsExactly(new OperationRow("CLEANUP", 0, 0, "COMMITTED", true),
                        new OperationRow("SLOT", scope.slotId(), 0, "COMMITTED", true));
        assertThat(jdbc.queryForList("""
                SELECT state FROM shift_publication_reservations WHERE shift_schedule_id = ? AND publication_generation = ?
                """, String.class, scope.scheduleId(), GENERATION)).containsExactly("COMMITTED", "COMMITTED");
        assertThat(jdbc.queryForObject("SELECT status FROM shift_budget_consumptions WHERE id = ?",
                String.class, scope.oldConsumptionId())).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForList("""
                SELECT amount FROM shift_budget_consumptions WHERE shift_id = ? AND slot_id = ?
                  AND user_id = ? AND publication_generation = ? AND status = 'PLANNED'
                """, BigDecimal.class, scope.scheduleId(), scope.slotId(), scope.userId(), GENERATION))
                .hasSize(1).first().satisfies(amount -> assertThat(amount).isEqualByComparingTo(NEW_AMOUNT));
        assertThat(jdbc.queryForObject("SELECT consumed_amount FROM shift_budget_allocations WHERE id = ?",
                BigDecimal.class, scope.allocationId())).isEqualByComparingTo(NEW_AMOUNT);

        assertThat(jdbc.queryForList("""
                SELECT event_type FROM shift_budget_publication_audit_receipts
                 WHERE execution_id = UUID_TO_BIN(?) AND shift_schedule_id = ? AND publication_generation = ?
                   AND organization_key = ?
                """, String.class, executionId.toString(), scope.scheduleId(), GENERATION, "O" + scope.organizationId()))
                .containsExactlyInAnyOrder(CANCEL_AUDIT, RECORD_AUDIT);
        assertThat(jdbc.queryForList("""
                SELECT JSON_UNQUOTE(JSON_EXTRACT(metadata, '$.cancelled_count')) FROM audit_logs
                 WHERE team_id = ? AND organization_id = ? AND event_type = ?
                """, String.class, scope.teamId(), scope.organizationId(), CANCEL_AUDIT)).containsExactly("1");
        assertThat(jdbc.queryForList("""
                SELECT JSON_UNQUOTE(JSON_EXTRACT(metadata, '$.recorded_count')) FROM audit_logs
                 WHERE team_id = ? AND organization_id = ? AND event_type = ?
                """, String.class, scope.teamId(), scope.organizationId(), RECORD_AUDIT)).containsExactly("1");
    }

    private void removeLifecycleRows(LifecycleData scope) {
        jdbc.update("DELETE FROM shift_budget_publication_audit_receipts WHERE shift_schedule_id = ?", scope.scheduleId());
        jdbc.update("DELETE FROM audit_logs WHERE team_id = ? AND organization_id = ? AND event_type IN (?, ?)",
                scope.teamId(), scope.organizationId(), CANCEL_AUDIT, RECORD_AUDIT);
        jdbc.update("DELETE FROM shift_budget_publication_operations WHERE shift_schedule_id = ?", scope.scheduleId());
        jdbc.update("DELETE FROM shift_budget_publication_executions WHERE shift_schedule_id = ?", scope.scheduleId());
        jdbc.update("DELETE FROM shift_publication_reservations WHERE shift_schedule_id = ?", scope.scheduleId());
        jdbc.update("DELETE FROM shift_budget_consumptions WHERE shift_id = ?", scope.scheduleId());
        jdbc.update("DELETE FROM shift_budget_allocations WHERE id = ?", scope.allocationId());
        jdbc.update("DELETE FROM shift_hourly_rates WHERE team_id = ? AND user_id = ?", scope.teamId(), scope.userId());
        jdbc.update("DELETE FROM shift_slots WHERE id = ?", scope.slotId());
        jdbc.update("DELETE FROM shift_schedules WHERE id = ?", scope.scheduleId());
        jdbc.update("DELETE FROM team_org_memberships WHERE team_id = ? AND organization_id = ?",
                scope.teamId(), scope.organizationId());
        jdbc.update("DELETE FROM teams WHERE id = ?", scope.teamId());
        jdbc.update("DELETE FROM organizations WHERE id = ?", scope.organizationId());
        jdbc.update("DELETE FROM users WHERE id = ?", scope.userId());
    }

    private boolean tableExists(String table) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                 WHERE table_schema = DATABASE() AND table_name = ?
                """, Integer.class, table) != 0;
    }

    private void apply(String script) {
        new ResourceDatabasePopulator(new ClassPathResource(script)).execute(dataSource);
    }

    private record LifecycleData(long scheduleId, long slotId, long organizationId, long teamId, long userId,
                                 long allocationId, long oldConsumptionId) { }

    private record OperationRow(String kind, long slotId, long userId, String state, boolean released) { }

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
        return publishInCurrentTransaction(event, LISTENER_ID);
    }

    private byte[] publishInCurrentTransaction(ShiftBudgetPublicationRequestedEvent event, String targetId) {
        publisher.publish(event);
        entityManager.flush();
        return jdbc.queryForObject("SELECT p.id FROM event_publication p WHERE " + OWNED_DELIVERY,
                byte[].class, targetId, event.executionId().toString());
    }

    private void replay(Fixture fixture) {
        replay(fixture.execution(), LISTENER_ID);
    }

    private void replay(UUID executionId, String targetId) {
        replay.resubmitIncompletePublications(publication ->
                publication instanceof TargetEventPublication target
                        && targetId.equals(target.getTargetIdentifier().getValue())
                        && publication.getEvent() instanceof ShiftBudgetPublicationRequestedEvent event
                        && event.executionId().equals(executionId));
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
        age(publicationId, LISTENER_ID);
    }

    private void age(byte[] publicationId, String targetId) {
        // 本番の5分cutoffを待たず、自分の本表の時刻だけを過去へ置く。payloadや補助行は変えない。
        assertThat(jdbc.update("""
                UPDATE event_publication SET publication_date = UTC_TIMESTAMP(6) - INTERVAL 10 MINUTE
                WHERE id = ? AND listener_id = ?
                """, publicationId, targetId)).isOne();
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

    /** 本番Registryの保存と配送を観測する試験用購読者。 */
    public static class Listener {
        private final ConcurrentMap<UUID, Probe> probes = new ConcurrentHashMap<>();

        public Probe register(UUID execution) {
            return register(execution, new Probe());
        }

        private Probe register(UUID execution, Probe probe) {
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
