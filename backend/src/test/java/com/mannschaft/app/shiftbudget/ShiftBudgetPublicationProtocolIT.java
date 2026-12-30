package com.mannschaft.app.shiftbudget;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.budget.entity.BudgetConfigEntity;
import com.mannschaft.app.budget.repository.BudgetConfigRepository;
import com.mannschaft.app.shift.api.ShiftBudgetPublicationRequestedEvent;
import com.mannschaft.app.shift.api.ShiftPublicationBudgetRateApi;
import com.mannschaft.app.shift.repository.ShiftHourlyRateRepository;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shift.service.ShiftScheduleService;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetConsumptionEntity;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetRateQueryRepository;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetFailedEventService;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationAllocationResolver;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationCompletionService;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationCoordinator;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationEffects;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationExecutionService;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationExecutionService.Progress;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.Completion;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.ExecutionKey;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.OperationKey;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationCleanup;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationCleanup.OrganizationSelection;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationRecord;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationRecord.Input;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationRecord.Outcome;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationRecord.RateProblem;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationRecord.SlotInput;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationRecord.SlotRate;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.mannschaft.app.shiftbudget.ShiftBudgetPublicationGenerationTestFixture.SLOT_DATE;
import static com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService.RecordResult.RECORDED;
import static com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationCoordinator.Status.COMMITTED;
import static com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationCoordinator.Status.UNAVAILABLE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/** 異なる所有TXを組み合わせ、公開変更と実際の清掃をMySQLで順序づける。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ShiftBudgetPublicationProtocolIT extends AbstractMySqlIntegrationTest {
    @Autowired private ShiftBudgetProperties shiftBudgetProperties;
    private static final long GENERATION = 3;
    private static final long ACTOR = 94733L;
    private static final BigDecimal AMOUNT = new BigDecimal("800.00");
    private static final String CANCELLATION_AUDIT = "SHIFT_BUDGET_CONSUMPTION_CANCELLED";
    private static final String RECORD_AUDIT = "SHIFT_BUDGET_CONSUMPTION_RECORDED";
    private static final String RATE_NOTICE = "SHIFT_BUDGET_HOURLY_RATE_MISSING";

    @Autowired private TransactionTemplate tx;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private DataSource dataSource;
    @Autowired private ShiftScheduleRepository schedules;
    @Autowired private ShiftSlotRepository slots;
    @Autowired private ShiftHourlyRateRepository rates;
    @Autowired private UserRepository users;
    @Autowired private ShiftBudgetAllocationRepository allocations;
    @Autowired private ShiftBudgetConsumptionRepository consumptions;
    @Autowired private ShiftScheduleService shift;
    @Autowired private ShiftBudgetConsumptionService budget;
    @Autowired private ShiftBudgetPublicationCoordinator coordinator;
    @Autowired private ShiftBudgetReservedPublicationCleanup reservedCleanup;
    @Autowired private ShiftBudgetReservedPublicationRecord reservedRecord;
    @Autowired private ShiftBudgetFailedEventService failedEvents;
    @Autowired private ObjectMapper mapper;
    @Autowired private ShiftBudgetPublicationEffects effects;
    @Autowired private ShiftBudgetPublicationCompletionService completionService;
    @Autowired private ShiftBudgetPublicationExecutionService executionService;
    @Autowired private BudgetConfigRepository budgetConfigs;
    @Autowired private ShiftBudgetFeatureService feature;
    @Autowired private ShiftBudgetRateQueryRepository rateQueries;
    @Autowired private ShiftPublicationBudgetRateApi hourlyRateApi;
    @Autowired private com.mannschaft.app.budget.service.ShiftBudgetCorrectionQueryService correctionQueries;
    @Autowired private com.mannschaft.app.shiftbudget.service.ShiftBudgetCorrectionDeltaReader correctionDeltaReader;
    @Autowired private com.mannschaft.app.shiftbudget.service.ShiftBudgetCorrectionConsistentRead correctionConsistentRead;
    @PersistenceContext private EntityManager em;

    private long scheduleId;
    private long teamId;
    private long organizationId;
    private long allocationId;
    private long consumptionId;
    private long slotId;
    private Long ratedUser;
    private Long unratedUser;

    @BeforeEach
    void fixture() {
        assertThat(shiftBudgetProperties.isEnabled())
                .as("シフト予算機能は test プロファイルで有効")
                .isTrue();
        // 共通MySQL基底はFlyway無効。制約と生成列がある製品DDLで置き換える。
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
        String nonce = UUID.randomUUID().toString().substring(0, 15);
        tx.executeWithoutResult(status -> {
            organizationId = TeamOrgFixtureHelper.insertOrganization(em, "公開照合組織", "protocol-" + nonce);
            teamId = TeamOrgFixtureHelper.insertTeam(em, "公開照合チーム", "protocol-" + nonce);
            var schedule = ShiftBudgetPublicationGenerationTestFixture.schedule(teamId, ACTOR);
            schedule.publish(ACTOR);
            schedule.setPublicationGeneration(GENERATION);
            scheduleId = schedules.save(schedule).getId();
            slotId = slots.save(ShiftBudgetPublicationGenerationTestFixture.slot(scheduleId, ACTOR)).getId();
            allocationId = allocations.save(ShiftBudgetPublicationGenerationTestFixture.allocation(
                    organizationId, teamId, ACTOR).toBuilder().consumedAmount(AMOUNT).build()).getId();
            consumptionId = consumptions.save(ShiftBudgetConsumptionEntity.builder()
                    .allocationId(allocationId).shiftId(scheduleId).slotId(slotId).userId(ACTOR)
                    .publicationGeneration(GENERATION - 1).workDate(SLOT_DATE)
                    .hourlyRateSnapshot(new BigDecimal("100.00")).hours(new BigDecimal("8.00"))
                    .currency("JPY").amount(AMOUNT).status(ShiftBudgetConsumptionStatus.PLANNED)
                    .recordedAt(SLOT_DATE.atTime(10, 0)).build()).getId();
        });
    }

    @AfterEach
    void cleanup() {
        if (scheduleId > 0) {
            jdbc.update("DELETE FROM shift_budget_publication_operations WHERE shift_schedule_id = ?", scheduleId);
            jdbc.update("DELETE FROM shift_budget_publication_executions WHERE shift_schedule_id = ?", scheduleId);
            jdbc.update("DELETE FROM shift_budget_failed_events WHERE organization_id = ? AND source_id = ?",
                    organizationId, scheduleId);
            jdbc.update("DELETE FROM shift_publication_reservations WHERE shift_schedule_id = ?", scheduleId);
            jdbc.update("DELETE FROM shift_budget_consumptions WHERE shift_id = ?", scheduleId);
            jdbc.update("DELETE FROM budget_threshold_alerts WHERE allocation_id = ?", allocationId);
            jdbc.update("DELETE FROM audit_logs WHERE team_id = ? AND event_type IN (?, ?)", teamId,
                    "BUDGET_THRESHOLD_ALERT_TRIGGERED", "WORKFLOW_NOT_CONFIGURED");
            jdbc.update("DELETE FROM shift_budget_allocations WHERE id = ?", allocationId);
            jdbc.update("DELETE FROM shift_hourly_rates WHERE team_id = ?", teamId);
            jdbc.update("DELETE FROM budget_configs WHERE scope_type = 'ORGANIZATION' AND scope_id = ?", organizationId);
            jdbc.update("DELETE FROM team_org_memberships WHERE team_id = ? AND organization_id = ?", teamId,
                    organizationId);
            if (tableExists("shift_budget_publication_audit_receipts")) {
                jdbc.update("DELETE FROM shift_budget_publication_audit_receipts WHERE shift_schedule_id = ?", scheduleId);
                jdbc.update("DELETE FROM audit_logs WHERE team_id = ? AND event_type IN (?, ?, ?)",
                        teamId, CANCELLATION_AUDIT, RECORD_AUDIT, RATE_NOTICE);
            }
            jdbc.update("""
                    DELETE FROM notification_fanout_job_messages WHERE job_id IN (
                        SELECT id FROM notification_fanout_jobs WHERE notification_type = ?
                            AND source_id = ? AND organization_id = ?
                    )
                    """, RATE_NOTICE, scheduleId, organizationId);
            jdbc.update("""
                    DELETE FROM notification_fanout_jobs WHERE notification_type = ?
                        AND source_id = ? AND organization_id = ?
                    """, RATE_NOTICE, scheduleId, organizationId);
            jdbc.update("DELETE FROM shift_slots WHERE schedule_id = ?", scheduleId);
            jdbc.update("DELETE FROM shift_schedules WHERE id = ?", scheduleId);
            jdbc.update("DELETE FROM scope_lifecycle_locks WHERE scope_kind = 'TEAM' AND scope_id = ?", teamId);
            jdbc.update("DELETE FROM teams WHERE id = ?", teamId);
            jdbc.update("DELETE FROM organizations WHERE id = ?", organizationId);
        }
        if (ratedUser != null && unratedUser != null) {
            jdbc.update("DELETE FROM users WHERE id IN (?, ?)", ratedUser, unratedUser);
        }
    }

    @Test
    void oldGenerationAndArchivedParentNeverReachTheBudgetWriter() {
        var old = OperationKey.cleanup(UUID.randomUUID(), scheduleId, GENERATION - 1);
        assertThat(coordinator.execute(old, () -> {
            throw new AssertionError("旧世代の予算清掃に達した");
        }).status()).isEqualTo(UNAVAILABLE);
        assertUnchanged();

        shift.transitionStatus(scheduleId, "ARCHIVED", ACTOR, teamId, 0L);
        assertThat(coordinator.execute(key(), () -> {
            throw new AssertionError("公開終了後の予算清掃に達した");
        }).status()).isEqualTo(UNAVAILABLE);
        // 通常のアーカイブ後取消は独立した既存購読であり、公開清掃の効果には数えない。
    }

    @Test
    void archiveFirstConflictsThenSucceedsAfterTheBudgetCommitAndReservationClose() throws Exception {
        var enteredWriter = new CountDownLatch(1);
        var finishWriter = new CountDownLatch(1);
        OperationKey key = key();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var write = executor.submit(() -> coordinator.execute(key, () -> {
                var result = budget.cancelReservedOldPlannedInCurrentTransaction(
                        scheduleId, GENERATION, Set.of(organizationId));
                enteredWriter.countDown();
                await(finishWriter);
                return JsonNodeFactory.instance.numberNode(result.cancelled());
            }));
            try {
                await(enteredWriter);
                assertThatThrownBy(() -> reservedCleanup.execute(UUID.randomUUID(), scheduleId,
                        GENERATION, Set.of(organizationId)))
                        .isInstanceOf(ShiftBudgetReservedPublicationCleanup.RetryRequiredException.class);
                var change = executor.submit(() -> {
                    assertThatThrownBy(() -> shift.transitionStatus(scheduleId, "ARCHIVED", ACTOR, teamId, 0L))
                            .hasMessageContaining("公開変更と予算操作が競合");
                });
                change.get(5, TimeUnit.SECONDS);
                assertThat(jdbc.queryForObject("SELECT status FROM shift_schedules WHERE id = ?",
                        String.class, scheduleId)).isEqualTo("PUBLISHED");
                assertUnchanged();
            } finally {
                finishWriter.countDown();
            }
            var committed = write.get(10, TimeUnit.SECONDS);
            assertThat(committed.status()).isEqualTo(COMMITTED);
            assertThat(committed.result().asInt()).isOne();
        }

        shift.transitionStatus(scheduleId, "ARCHIVED", ACTOR, teamId, 0L);
        assertThat(jdbc.queryForObject("SELECT status FROM shift_schedules WHERE id = ?",
                String.class, scheduleId)).isEqualTo("ARCHIVED");
        assertThat(jdbc.queryForObject("SELECT status FROM shift_budget_consumptions WHERE id = ?",
                String.class, consumptionId)).isEqualTo("CANCELLED");
        assertThat(amount()).isZero();
        assertThat(coordinator.execute(key, () -> {
            throw new AssertionError("確定済み清掃を繰り返した");
        }).result().asInt()).isOne();
        assertThat(amount()).isZero();
    }

    @Test
    void storedCleanupReturnsTheSameOrganizationAndAllocationResultOnReplay() {
        var executionId = UUID.randomUUID();
        var first = reservedCleanup.execute(executionId, scheduleId, GENERATION, Set.of(organizationId));
        assertThat(first.accepted()).isTrue();
        assertThat(first.cancellation().cancelled()).isOne();
        assertThat(first.cancellation().cancelledByOrganization()).containsEntry(organizationId, 1L);
        assertThat(first.cancellation().cancelledAllocationOrganizations()).containsEntry(allocationId, organizationId);
        assertThat(amount()).isZero();

        // 同じ実行の再送では、初回確定時の集計・組織を再読する。
        var replay = reservedCleanup.execute(executionId, scheduleId, GENERATION, Set.of());
        assertThat(replay).isEqualTo(first);
        assertThat(amount()).isZero();

        var noOlderRows = reservedCleanup.execute(UUID.randomUUID(), scheduleId, GENERATION, Set.of(organizationId));
        assertThat(noOlderRows.accepted()).isTrue();
        assertThat(noOlderRows.cancellation().cancelled()).isZero();
        var stale = reservedCleanup.execute(UUID.randomUUID(), scheduleId, GENERATION - 1, Set.of(organizationId));
        assertThat(stale.accepted()).isFalse();
        assertThat(stale.cancellation().cancelled()).isZero();
    }

    @Test
    void cleanupAndOrganizationAuditDeduplicateWhenTheExecutionIsReplayed() {
        if (!tableExists("shift_budget_publication_audit_receipts")) {
            apply("db/migration/V291.20261208040000__create_shift_budget_publication_audit_receipts.sql");
        }
        var executionId = UUID.randomUUID();
        try {
            // 清掃確定後に応答を失った購読が、台帳から別の所有TXへ監査を引き継ぐ。
            reservedCleanup.execute(executionId, scheduleId, GENERATION, Set.of(organizationId));
            assertThat(amount()).isZero();
            var key = new ExecutionKey(executionId, scheduleId, GENERATION);
            var event = new ShiftBudgetPublicationRequestedEvent(executionId, scheduleId, teamId, GENERATION,
                    ACTOR, Instant.parse("2026-12-09T01:00:00Z"));
            var cleanupOnly = effects.readCommitted(key);
            assertThat(cleanupOnly.completion()).isEmpty();
            assertThat(cleanupOnly.cleanup().orElseThrow().cancelledByOrganization())
                    .containsExactlyEntriesOf(Map.of(organizationId, 1L));
            assertThat(cleanupOnly.records()).isEmpty();

            var record = reservedRecord.execute(recordKey(executionId, ACTOR), teamId,
                    date -> Optional.of(new Input(allocationId, organizationId, new BigDecimal("100.00"))));
            var withRecord = effects.readCommitted(key);
            assertThat(withRecord.cleanup()).isEqualTo(cleanupOnly.cleanup());
            assertThat(withRecord.records()).containsExactly(
                    new ShiftBudgetPublicationEffects.CommittedRecord(slotId, ACTOR, record));

            var otherExecution = UUID.randomUUID();
            reservedCleanup.execute(otherExecution, scheduleId, GENERATION, Set.of(organizationId));
            var other = effects.readCommitted(new ExecutionKey(otherExecution, scheduleId, GENERATION));
            assertThat(other.cleanup().orElseThrow().cancelled()).isZero();
            assertThat(other.records()).isEmpty();
            assertThatThrownBy(() -> effects.readCommitted(new ExecutionKey(executionId, scheduleId, GENERATION - 1)))
                    .isInstanceOf(IllegalArgumentException.class);

            // 枠が消え、公開世代が不受理となっても、先にコミットした結果と未処理の引き継ぎは残る。
            jdbc.update("UPDATE shift_slots SET deleted_at = CURRENT_TIMESTAMP WHERE id = ?", slotId);
            jdbc.update("UPDATE shift_schedules SET status = 'ARCHIVED' WHERE id = ?", scheduleId);
            var staleExecution = UUID.randomUUID();
            assertThat(reservedCleanup.execute(staleExecution, scheduleId, GENERATION, Set.of(organizationId))
                    .accepted()).isFalse();
            assertThat(effects.readCommitted(new ExecutionKey(staleExecution, scheduleId, GENERATION)).cleanup())
                    .isEmpty();
            assertThat(effects.readCommitted(key)).isEqualTo(withRecord);

            assertThat(effects.recordCancellationAudits(event)).isOne();
            // 最初の監査の確定応答も失った場合、同じ業務キーで受領を照合する。
            assertThat(effects.recordCancellationAudits(event)).isZero();
            assertThat(effects.readCommitted(key).completion()).isEmpty();

            assertThat(jdbc.queryForObject("SELECT status FROM shift_budget_consumptions WHERE id = ?",
                    String.class, consumptionId)).isEqualTo("CANCELLED");
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM shift_budget_publication_audit_receipts WHERE shift_schedule_id = ?
                    """, Long.class, scheduleId)).isOne();
            assertThat(jdbc.query("""
                    SELECT organization_id, JSON_UNQUOTE(JSON_EXTRACT(metadata, '$.cancelled_count')) AS cancelled_count
                    FROM audit_logs WHERE team_id = ? AND event_type = ?
                    """, (rs, row) -> Map.entry(rs.getLong("organization_id"), rs.getLong("cancelled_count")),
                    teamId, CANCELLATION_AUDIT)).containsExactly(Map.entry(organizationId, 1L));
        } finally {
            jdbc.update("DELETE FROM audit_logs WHERE team_id = ? AND event_type = ?", teamId, CANCELLATION_AUDIT);
            jdbc.update("DELETE FROM shift_budget_publication_audit_receipts WHERE shift_schedule_id = ?", scheduleId);
        }
    }

    @Test
    void recordAfterCleanupRollsBackWithItsResultAndReplaysTheCommittedResult() {
        var executionId = UUID.randomUUID();
        var cleanup = reservedCleanup.execute(executionId, scheduleId, GENERATION, Set.of(organizationId));
        assertThat(cleanup.accepted()).isTrue();
        assertThat(cleanup.cancellation().cancelled()).isOne();
        assertThat(amount()).isZero();

        var key = OperationKey.record(executionId, scheduleId, GENERATION, slotId, ACTOR);
        assertThatThrownBy(() -> coordinator.execute(key, () -> {
            assertThat(recordReservedConsumption()).isEqualTo(RECORDED);
            throw new IllegalStateException("消化書込み後・予算確定前に停止");
        })).isInstanceOf(IllegalStateException.class).hasMessage("消化書込み後・予算確定前に停止");
        assertThat(currentGenerationConsumptionCount()).isZero();
        assertThat(amount()).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT state FROM shift_budget_publication_operations
                WHERE shift_schedule_id = ? AND slot_id = ?
                """, String.class, scheduleId, slotId)).isEqualTo("GRANTED");

        // 初回の成功応答を無視し、永続化した同じ実行を再配送する。
        coordinator.execute(key, () -> JsonNodeFactory.instance.textNode(recordReservedConsumption().name()));
        var replay = coordinator.execute(key, () -> {
            throw new AssertionError("確定済みの消化を書き込もうとした");
        });
        assertThat(replay.status()).isEqualTo(COMMITTED);
        assertThat(replay.result().asText()).isEqualTo(RECORDED.name());
        assertThat(currentGenerationConsumptionCount()).isOne();
        assertThat(amount()).isEqualByComparingTo(AMOUNT);
        assertThat(jdbc.queryForObject("SELECT status FROM shift_budget_consumptions WHERE id = ?",
                String.class, consumptionId)).isEqualTo("CANCELLED");
        assertThat(activeReservationCount()).isZero();
    }

    @Test
    void archivingBetweenCleanupAndRecordingRejectsTheRecordingEvenWhenCleanupWasAccepted() {
        var executionId = UUID.randomUUID();
        var cleanup = reservedCleanup.execute(executionId, scheduleId, GENERATION, Set.of(organizationId));
        assertThat(cleanup.accepted()).isTrue();
        assertThat(cleanup.cancellation().cancelled()).isOne();
        assertThat(activeReservationCount()).isZero();

        shift.transitionStatus(scheduleId, "ARCHIVED", ACTOR, teamId, 0L);
        assertThat(jdbc.queryForObject("SELECT status FROM shift_schedules WHERE id = ?",
                String.class, scheduleId)).isEqualTo("ARCHIVED");
        assertThat(reservedCleanup.execute(executionId, scheduleId, GENERATION, Set.of(organizationId)))
                .isEqualTo(cleanup);

        var key = OperationKey.record(executionId, scheduleId, GENERATION, slotId, ACTOR);
        var result = coordinator.execute(key, () -> {
            throw new AssertionError("アーカイブ後の消化書込みに達した");
        });
        assertThat(result.status()).isEqualTo(UNAVAILABLE);
        assertThat(currentGenerationConsumptionCount()).isZero();
        assertThat(amount()).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM shift_budget_publication_operations
                WHERE shift_schedule_id = ? AND slot_id = ?
                    AND state = 'ABORTED' AND result IS NULL AND released_at IS NOT NULL
                """, Long.class, scheduleId, slotId)).isOne();
        assertThat(activeReservationCount()).isZero();
    }

    @Test
    void reservedRecordUsesCurrentSlotDateHoursAndAssignedUsersAndReplaysTheStoredResult() {
        var executionId = UUID.randomUUID();
        var workDate = SLOT_DATE.plusDays(1);
        tx.executeWithoutResult(status -> slots.findById(slotId).orElseThrow().applyUpdate(
                workDate, LocalTime.of(22, 0), LocalTime.of(1, 30), null, null, null, null, true));
        assertThat(reservedCleanup.execute(executionId, scheduleId, GENERATION, Set.of(organizationId)).accepted())
                .isTrue();

        var first = reservedRecord.execute(recordKey(executionId, ACTOR), teamId, date -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(date).isEqualTo(workDate);
            assertThat(activeReservationCount()).isOne();
            return Optional.of(new Input(allocationId, organizationId, new BigDecimal("200.00")));
        });
        assertThat(first.outcome()).isEqualTo(Outcome.PROCESSED);
        assertThat(first.recordResult()).isEqualTo(RECORDED);
        assertThat(first.allocationId()).isEqualTo(allocationId);
        assertThat(first.organizationId()).isEqualTo(organizationId);

        assertThat(reservedRecord.execute(recordKey(executionId, ACTOR), teamId, date -> {
            throw new AssertionError("確定済みの計上入力を取り直した");
        })).isEqualTo(first);
        assertThat(currentGenerationConsumptionCount()).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT work_date FROM shift_budget_consumptions
                WHERE shift_id = ? AND slot_id = ? AND publication_generation = ?
                """, LocalDate.class, scheduleId, slotId, GENERATION)).isEqualTo(workDate);
        assertThat(amount()).isEqualByComparingTo("700.00");
        assertThat(activeReservationCount()).isZero();
    }

    @Test
    void reservedRecordSkipsDeletedMissingAndUnassignedSlotsWithoutResolvingBudgetInputs() {
        var executionId = UUID.randomUUID();
        assertThat(reservedCleanup.execute(executionId, scheduleId, GENERATION, Set.of(organizationId)).accepted())
                .isTrue();
        var missing = OperationKey.record(executionId, scheduleId, GENERATION, Long.MAX_VALUE, ACTOR);
        assertThat(reservedRecord.execute(missing, teamId, date -> {
            throw new AssertionError("存在しない勤務枠の計上入力を解決した");
        }).outcome()).isEqualTo(Outcome.SLOT_UNAVAILABLE);

        var unassigned = recordKey(executionId, ACTOR + 1);
        assertThat(reservedRecord.execute(unassigned, teamId, date -> {
            throw new AssertionError("割当されていない利用者の計上入力を解決した");
        }).outcome()).isEqualTo(Outcome.USER_UNASSIGNED);

        jdbc.update("UPDATE shift_slots SET deleted_at = CURRENT_TIMESTAMP WHERE id = ?", slotId);
        var deleted = recordKey(executionId, ACTOR);
        assertThat(reservedRecord.execute(deleted, teamId, date -> {
            throw new AssertionError("削除済み勤務枠の計上入力を解決した");
        }).outcome()).isEqualTo(Outcome.SLOT_UNAVAILABLE);

        assertThat(currentGenerationConsumptionCount()).isZero();
        assertThat(failureReasons()).isEmpty();
        assertThat(activeReservationCount()).isZero();
    }

    @Test
    void rateFailureRollsBackWithItsJournalAndHandoffIsWrittenOnceAfterRetry() {
        var executionId = UUID.randomUUID();
        assertThat(reservedCleanup.execute(executionId, scheduleId, GENERATION, Set.of(organizationId)).accepted())
                .isTrue();
        var key = recordKey(executionId, ACTOR);
        assertThatThrownBy(() -> reservedRecord.execute(key, teamId, date -> {
            throw new IllegalStateException("時給の読み取りに失敗");
        })).isInstanceOf(IllegalStateException.class).hasMessage("時給の読み取りに失敗");
        assertThat(failureReasons()).isEmpty();
        assertThat(activeReservationCount()).isOne();

        var interruptedFailureService = mock(ShiftBudgetFailedEventService.class);
        doAnswer(call -> {
            failedEvents.recordFailureInCurrentTransaction(call.getArgument(0), call.getArgument(1),
                    call.getArgument(2), call.getArgument(3), call.getArgument(4));
            throw new IllegalStateException("失敗行の記録後・予算確定前に停止");
        }).when(interruptedFailureService).recordFailureInCurrentTransaction(anyLong(), any(), anyLong(),
                anyMap(), anyString());
        var interrupted = new ShiftBudgetReservedPublicationRecord(coordinator, budget, interruptedFailureService, mapper,
                correctionQueries, correctionDeltaReader, correctionConsistentRead);

        assertThatThrownBy(() -> interrupted.execute(key, teamId,
                date -> Optional.of(new Input(allocationId, organizationId, null))))
                .isInstanceOf(IllegalStateException.class).hasMessage("失敗行の記録後・予算確定前に停止");
        assertThat(failureReasons()).isEmpty();
        assertThat(activeReservationCount()).isOne();
        assertThat(effects.readCommitted(key.execution()).records()).isEmpty();

        var committed = reservedRecord.execute(key, teamId,
                date -> Optional.of(new Input(allocationId, organizationId, null)));
        assertThat(committed.outcome()).isEqualTo(Outcome.HANDED_OFF);
        assertThat(committed.rateProblem()).isEqualTo(ShiftBudgetReservedPublicationRecord.RateProblem.MISSING);
        assertThat(reservedRecord.execute(key, teamId, date -> {
            throw new AssertionError("引き継ぎ済みの時給を取り直した");
        })).isEqualTo(committed);
        assertThat(failureReasons()).containsExactly("MISSING");

        var anotherExecution = UUID.randomUUID();
        assertThat(reservedCleanup.execute(anotherExecution, scheduleId, GENERATION, Set.of(organizationId)).accepted())
                .isTrue();
        var another = reservedRecord.execute(recordKey(anotherExecution, ACTOR), teamId,
                date -> Optional.of(new Input(allocationId, organizationId, BigDecimal.ZERO)));
        assertThat(another.outcome()).isEqualTo(Outcome.HANDED_OFF);
        assertThat(another.rateProblem()).isEqualTo(ShiftBudgetReservedPublicationRecord.RateProblem.NON_POSITIVE);
        assertThat(failureReasons()).containsExactlyInAnyOrder("MISSING", "NON_POSITIVE");
        assertThat(currentGenerationConsumptionCount()).isZero();
        assertThat(activeReservationCount()).isZero();
    }

    @Test
    void slotReceiptRecordsAllCurrentAssigneesAndReplaysWithoutPersonalData() throws Exception {
        long secondUser = ACTOR + 1;
        replaceAssignments(secondUser, ACTOR);
        jdbc.update("UPDATE shift_budget_allocations SET allocated_amount = 1800.00 WHERE id = ?", allocationId);
        var key = OperationKey.slot(UUID.randomUUID(), scheduleId, GENERATION, slotId);
        assertThatThrownBy(() -> reservedRecord.executeSlot(key, teamId, (date, users) -> {
            throw new AssertionError("清掃前に勤務枠の入力を解決した");
        })).isInstanceOf(IllegalStateException.class).hasMessageContaining("清掃の確定結果");
        assertThat(reservedCleanup.execute(key.executionId(), scheduleId, GENERATION, Set.of(organizationId)).accepted())
                .isTrue();

        var first = reservedRecord.executeSlot(key, teamId, (date, users) -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(activeReservationCount()).isOne();
            assertThat(date).isEqualTo(SLOT_DATE);
            assertThat(users).containsExactly(secondUser, ACTOR);
            return Optional.of(new SlotInput(allocationId, organizationId, List.of(
                    new SlotRate(ACTOR, new BigDecimal("100.00")),
                    new SlotRate(secondUser, new BigDecimal("200.00")))));
        });
        assertThat(first.outcome()).isEqualTo(Outcome.PROCESSED);
        assertThat(first.recordCounts()).containsExactlyEntriesOf(Map.of(RECORDED, 2));
        assertThat(first.rateProblems()).isEmpty();
        assertThat(first.firstThresholdAmounts()).containsOnlyKeys(80, 100, 120);
        assertThat(first.firstThresholdAmounts().get(80)).isEqualByComparingTo("1600.00");
        assertThat(first.firstThresholdAmounts().get(100)).isEqualByComparingTo("2400.00");
        assertThat(first.firstThresholdAmounts().get(120)).isEqualByComparingTo("2400.00");
        assertThat(first.organizationId()).isEqualTo(organizationId);
        assertThat(amount()).isEqualByComparingTo("2400.00");
        assertThat(usersRecordedInCurrentGeneration()).containsExactly(ACTOR, secondUser);
        assertThat(activeReservationCount()).isZero();

        replaceAssignments(secondUser);
        assertThat(reservedRecord.executeSlot(key, teamId, (date, users) -> {
            throw new AssertionError("確定済み勤務枠の割当・時給を取り直した");
        })).isEqualTo(first);
        assertThat(usersRecordedInCurrentGeneration()).containsExactly(ACTOR, secondUser);
        var saved = effects.readCommitted(key.execution());
        assertThat(saved.records()).isEmpty();
        assertThat(saved.slots()).containsExactly(new ShiftBudgetPublicationEffects.CommittedSlot(slotId, first));

        var row = jdbc.queryForMap("""
                SELECT user_id, result FROM shift_budget_publication_operations
                WHERE shift_schedule_id = ? AND slot_id = ? AND operation_kind = 'SLOT'
                """, scheduleId, slotId);
        assertThat(((Number) row.get("user_id")).longValue()).isZero();
        var resultJson = mapper.readTree(row.get("result").toString());
        assertThat(resultJson.path("version").asInt()).isEqualTo(2);
        assertThat(resultJson.path("result").properties().stream().map(Map.Entry::getKey)).containsExactlyInAnyOrder(
                "outcome", "allocationId", "organizationId", "recordCounts", "rateProblems", "firstThresholdAmounts");
        assertThat(resultJson.path("result").path("recordCounts").path("RECORDED").asInt()).isEqualTo(2);
        var thresholds = resultJson.path("result").path("firstThresholdAmounts");
        assertThat(thresholds.path("80").isNumber()).isTrue();
        assertThat(thresholds.path("80").decimalValue()).isEqualByComparingTo("1600.00");
    }

    @Test
    void slotReceiptRejectsIncompleteInputAndHandsOffMissingRatesWithTheWholeSlot() {
        long secondUser = ACTOR + 1;
        long thirdUser = ACTOR + 2;
        replaceAssignments(ACTOR, secondUser, thirdUser);
        var key = OperationKey.slot(UUID.randomUUID(), scheduleId, GENERATION, slotId);
        assertThat(reservedCleanup.execute(key.executionId(), scheduleId, GENERATION, Set.of(organizationId)).accepted())
                .isTrue();

        var positive = new SlotRate(ACTOR, new BigDecimal("100.00"));
        assertThatThrownBy(() -> reservedRecord.executeSlot(key, teamId, (date, users) ->
                Optional.of(new SlotInput(allocationId, organizationId, List.of(positive)))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("割当");
        assertThat(failureReasons()).isEmpty();
        assertThat(usersRecordedInCurrentGeneration()).isEmpty();
        assertThat(effects.readCommitted(key.execution()).slots()).isEmpty();

        var rates = new SlotInput(allocationId, organizationId, List.of(
                positive, new SlotRate(secondUser, null), new SlotRate(thirdUser, BigDecimal.ZERO)));
        var interruptedFailureService = mock(ShiftBudgetFailedEventService.class);
        doAnswer(call -> {
            failedEvents.recordPublicationRateFailureInCurrentTransaction(
                    call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3),
                    call.getArgument(4), call.getArgument(5), call.getArgument(6), call.getArgument(7));
            throw new IllegalStateException("勤務枠の予算確定前に停止");
        }).when(interruptedFailureService).recordPublicationRateFailureInCurrentTransaction(
                any(), anyLong(), anyLong(), anyLong(), any(), anyLong(), anyLong(), any());
        var interrupted = new ShiftBudgetReservedPublicationRecord(coordinator, budget, interruptedFailureService, mapper,
                correctionQueries, correctionDeltaReader, correctionConsistentRead);
        assertThatThrownBy(() -> interrupted.executeSlot(key, teamId, (date, users) -> Optional.of(rates)))
                .isInstanceOf(IllegalStateException.class).hasMessage("勤務枠の予算確定前に停止");
        assertThat(usersRecordedInCurrentGeneration()).isEmpty();
        assertThat(failureReasons()).isEmpty();
        assertThat(amount()).isZero();

        var first = reservedRecord.executeSlot(key, teamId, (date, users) -> Optional.of(rates));
        assertThat(first.outcome()).isEqualTo(Outcome.HANDED_OFF);
        assertThat(first.recordCounts()).containsExactlyEntriesOf(Map.of(RECORDED, 1));
        assertThat(first.rateProblems()).containsExactlyInAnyOrderEntriesOf(
                Map.of(RateProblem.MISSING, 1, RateProblem.NON_POSITIVE, 1));
        assertThat(usersRecordedInCurrentGeneration()).containsExactly(ACTOR);
        assertThat(amount()).isEqualByComparingTo(AMOUNT);
        assertThat(failureReasons()).containsExactlyInAnyOrder("MISSING", "NON_POSITIVE");
        assertThat(reservedRecord.executeSlot(key, teamId, (date, users) -> {
            throw new AssertionError("確定済み勤務枠の時給不備を再処理した");
        })).isEqualTo(first);
        assertThat(failureReasons()).containsExactlyInAnyOrder("MISSING", "NON_POSITIVE");
        assertThat(activeReservationCount()).isZero();
    }

    private void replaceAssignments(Long... assigned) {
        tx.executeWithoutResult(status -> slots.findById(slotId).orElseThrow()
                .updateAssignedUserIds(mapper.valueToTree(List.of(assigned)).toString()));
    }

    private List<Long> usersRecordedInCurrentGeneration() {
        return jdbc.queryForList("""
                SELECT user_id FROM shift_budget_consumptions
                WHERE shift_id = ? AND slot_id = ? AND publication_generation = ?
                ORDER BY user_id
                """, Long.class, scheduleId, slotId, GENERATION);
    }

    @Test
    void plannedCleanupRetainsItsFirstSlotSelectionAndDoesNotReadNewLiveSlotsOnReplay() {
        var key = new ExecutionKey(UUID.randomUUID(), scheduleId, GENERATION);
        assertThatThrownBy(() -> reservedCleanup.executePlanned(key, plannedSlots -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(activeReservationCount()).isOne();
            assertThat(plannedSlots).extracting(input -> input.slotId()).containsExactly(slotId);
            throw new IllegalStateException("対象確定後・清掃前に停止");
        })).isInstanceOf(IllegalStateException.class).hasMessage("対象確定後・清掃前に停止");
        assertThat(coordinator.readPlannedSlots(key)).contains(List.of(slotId));
        assertUnchanged();

        // 回復後には勤務枠が変更され得る。凍結済みの対象に新しい枠を加えない。
        coordinator.recover(java.time.Instant.now().plusSeconds(60), 100);
        long newSlot = tx.execute(status -> slots.save(
                ShiftBudgetPublicationGenerationTestFixture.slot(scheduleId, ACTOR + 1)).getId());
        var first = reservedCleanup.executePlanned(key, plannedSlots -> {
            assertThat(plannedSlots).extracting(input -> input.slotId()).containsExactly(slotId);
            return new OrganizationSelection(Set.of(organizationId), false);
        });
        assertThat(first.cleanup().cancellation().cancelled()).isOne();
        assertThat(first.slotIds()).containsExactly(slotId);
        assertThat(amount()).isZero();
        assertThat(reservedCleanup.executePlanned(key, plannedSlots -> {
            throw new AssertionError("確定済み清掃の計上先を取り直した");
        })).isEqualTo(first);
        assertThatThrownBy(() -> reservedRecord.executeSlot(
                OperationKey.slot(key.executionId(), scheduleId, GENERATION, newSlot),
                teamId, (date, users) -> Optional.empty()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(activeReservationCount()).isZero();
    }

    @Test
    void thresholdReplayUsesFirstCleanupAndSlotAmountsAfterBalanceChanges() {
        jdbc.update("""
                UPDATE shift_budget_allocations SET allocated_amount = 2000.00, consumed_amount = 2500.00
                WHERE id = ?
                """, allocationId);
        var key = new ExecutionKey(UUID.randomUUID(), scheduleId, GENERATION);
        assertThat(reservedCleanup.executePlanned(key, slots -> new OrganizationSelection(Set.of(organizationId), false))
                .cleanup()
                .cancellation().cancelled()).isOne();
        assertThat(amount()).isEqualByComparingTo("1700.00");
        var savedCleanup = effects.readCommitted(key).cleanupThresholdAmounts();
        assertThat(savedCleanup).containsOnlyKeys(allocationId);
        assertThat(savedCleanup.get(allocationId)).containsOnlyKeys(80);
        assertThat(savedCleanup.get(allocationId).get(80)).isEqualByComparingTo("1700.00");

        var slotKey = OperationKey.slot(key.executionId(), scheduleId, GENERATION, slotId);
        var recorded = reservedRecord.executeSlot(slotKey, teamId, (date, assignees) ->
                Optional.of(new SlotInput(allocationId, organizationId,
                        List.of(new SlotRate(ACTOR, new BigDecimal("100.00"))))));
        assertThat(recorded.firstThresholdAmounts()).containsOnlyKeys(80, 100, 120);
        assertThat(amount()).isEqualByComparingTo("2500.00");

        jdbc.update("UPDATE shift_budget_allocations SET consumed_amount = 100.00 WHERE id = ?", allocationId);
        effects.triggerThresholdAlerts(key);
        effects.triggerThresholdAlerts(key);
        var savedAlerts = jdbc.query("""
                SELECT threshold_percent, consumed_amount_at_trigger FROM budget_threshold_alerts
                WHERE allocation_id = ? ORDER BY threshold_percent
                """, (row, index) -> Map.entry(row.getInt(1), row.getBigDecimal(2)), allocationId);
        assertThat(savedAlerts).containsExactly(
                Map.entry(80, new BigDecimal("1700")),
                Map.entry(100, new BigDecimal("2500")),
                Map.entry(120, new BigDecimal("2500")));
        assertThat(amount()).isEqualByComparingTo("100.00");
    }

    @Test
    void executionRunsRealCleanupBeforeRecordingAndReplaysCommittedRatesAndAudit() {
        enableFlowFixture();
        replaceAssignments(ratedUser, unratedUser);
        var event = publicationRequest();
        var key = new ExecutionKey(event.executionId(), scheduleId, GENERATION);

        var first = executionService.execute(event);
        assertThat(first.progress()).isEqualTo(Progress.READY);
        assertThat(first.committed().cleanup().orElseThrow().cancelled()).isOne();
        assertThat(first.committed().slots()).hasSize(1);
        assertThat(first.committed().slots().getFirst().result().recordCounts())
                .containsExactlyEntriesOf(Map.of(RECORDED, 1));
        assertThat(first.committed().slots().getFirst().result().rateProblems())
                .containsExactlyEntriesOf(Map.of(RateProblem.MISSING, 1));
        assertThat(failureReasons()).containsExactly("MISSING");
        assertThat(usersRecordedInCurrentGeneration()).containsExactly(ratedUser);
        assertThat(amount()).isEqualByComparingTo("1000.00");
        assertThat(cancellationAuditCount()).isOne();
        assertThat(coordinator.findExecutionCompletion(key)).isEmpty();

        jdbc.update("DELETE FROM shift_hourly_rates WHERE team_id = ?", teamId);
        replaceAssignments(unratedUser);
        assertThat(executionService.execute(event)).isEqualTo(first);
        assertThat(failureReasons()).containsExactly("MISSING");
        assertThat(cancellationAuditCount()).isOne();
        assertThat(coordinator.findExecutionCompletion(key)).isEmpty();
    }

    @Test
    void staleExecutionRetainsEarlierWorkAndHandsOffItsPendingCancellationAudit() {
        enableFlowFixture();
        replaceAssignments(ratedUser);
        long otherSlot = tx.execute(status -> slots.save(
                ShiftBudgetPublicationGenerationTestFixture.slot(scheduleId, unratedUser)).getId());
        var event = publicationRequest();
        var key = new ExecutionKey(event.executionId(), scheduleId, GENERATION);
        assertThat(reservedCleanup.executePlanned(key, slots -> new OrganizationSelection(Set.of(organizationId), false))
                .slotIds())
                .containsExactly(slotId, otherSlot);
        var first = reservedRecord.executeSlot(OperationKey.slot(event.executionId(), scheduleId, GENERATION, slotId),
                teamId, (date, users) -> Optional.of(new SlotInput(allocationId, organizationId,
                        List.of(new SlotRate(ratedUser, new BigDecimal("125.00"))))));
        assertThat(cancellationAuditCount()).isZero();

        jdbc.update("UPDATE shift_schedules SET status = 'ARCHIVED' WHERE id = ?", scheduleId);
        var stale = executionService.execute(event);
        assertThat(stale.progress()).isEqualTo(Progress.STALE);
        assertThat(stale.committed().slots()).containsExactly(
                new ShiftBudgetPublicationEffects.CommittedSlot(slotId, first));
        assertThat(usersRecordedInCurrentGeneration()).containsExactly(ratedUser);
        assertThat(cancellationAuditCount()).isOne();
        assertThat(coordinator.findExecutionCompletion(key)).isEmpty();
        assertThat(completionService.complete(event)).isEqualTo(Completion.STALE);
        assertThat(auditMetadata(RECORD_AUDIT)).hasSize(1);
        var sealed = executionService.execute(event);
        assertThat(sealed.progress()).isEqualTo(Progress.SEALED);
        assertThat(sealed.committed().completion()).contains(Completion.STALE);
        assertThat(sealed.committed().slots()).isEmpty();
        assertThat(cancellationAuditCount()).isOne();
    }

    @Test
    void completionValidatesRateGroupsBeforeAuditAndQueuesOneNoticeForDistinctUsers() throws Exception {
        enableFlowFixture();
        jdbc.update("UPDATE shift_budget_allocations SET allocated_amount = 1200 WHERE id = ?", allocationId);
        replaceAssignments(ratedUser, unratedUser);
        long secondSlot = tx.execute(status -> slots.save(
                ShiftBudgetPublicationGenerationTestFixture.slot(scheduleId, unratedUser)).getId());
        var event = publicationRequest();
        var key = new ExecutionKey(event.executionId(), scheduleId, GENERATION);
        assertThat(executionService.execute(event).progress()).isEqualTo(Progress.READY);

        jdbc.update("""
                UPDATE shift_budget_failed_events SET payload = JSON_SET(payload, '$.reason', 'NON_POSITIVE')
                WHERE organization_id = ? AND source_id = ? AND JSON_EXTRACT(payload, '$.slot_id') = ?
                """, organizationId, scheduleId, secondSlot);
        assertThatThrownBy(() -> completionService.complete(event)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("時給不備");
        assertThat(coordinator.findExecutionCompletion(key)).isEmpty();
        assertThat(fanoutNoticeCount()).isZero();
        assertThat(auditMetadata(RECORD_AUDIT)).isEmpty();
        assertThat(jdbc.queryForList("SELECT threshold_percent FROM budget_threshold_alerts WHERE allocation_id = ?",
                Integer.class, allocationId)).isEmpty();

        jdbc.update("""
                UPDATE shift_budget_failed_events SET payload = JSON_SET(payload, '$.reason', 'MISSING')
                WHERE organization_id = ? AND source_id = ? AND JSON_EXTRACT(payload, '$.slot_id') = ?
                """, organizationId, scheduleId, secondSlot);
        replaceAssignments(ratedUser);
        assertThat(completionService.complete(event)).isEqualTo(Completion.HANDED_OFF);
        assertThat(completionService.complete(event)).isEqualTo(Completion.HANDED_OFF);
        assertThat(coordinator.findExecutionCompletion(key)).contains(Completion.HANDED_OFF);
        assertThat(fanoutNoticeCount()).isOne();
        assertThat(cancellationAuditCount()).isOne();
        assertThat(jdbc.queryForList("SELECT threshold_percent FROM budget_threshold_alerts WHERE allocation_id = ?",
                Integer.class, allocationId)).containsExactly(80);

        var recorded = mapper.readTree(auditMetadata(RECORD_AUDIT).getFirst());
        assertThat(recorded.path("recorded_count").asInt()).isEqualTo(1);
        assertThat(recorded.path("skipped_count").asInt()).isEqualTo(2);
        assertThat(recorded.path("missing_hourly_rate_count").asInt()).isEqualTo(1);
        var missing = mapper.readTree(auditMetadata(RATE_NOTICE).getFirst());
        assertThat(missing.path("missing_count").asInt()).isEqualTo(1);
        assertThat(missing.path("missing_user_ids").get(0).asLong()).isEqualTo(unratedUser);
        assertThat(auditMetadata(RATE_NOTICE)).hasSize(1);
    }

    @Test
    void completionAuditsUnresolvedUnassignedSlotOnceAtTeamScope() throws Exception {
        enableFlowFixture();
        replaceAssignments();
        jdbc.update("DELETE FROM team_org_memberships WHERE team_id = ? AND organization_id = ?",
                teamId, organizationId);
        jdbc.update("DELETE FROM shift_budget_consumptions WHERE id = ?", consumptionId);
        jdbc.update("UPDATE shift_budget_allocations SET consumed_amount = 0 WHERE id = ?", allocationId);
        var event = publicationRequest();
        assertThat(completionService.complete(event)).isEqualTo(Completion.SUCCEEDED);
        assertThat(completionService.complete(event)).isEqualTo(Completion.SUCCEEDED);
        assertThat(auditMetadata(RECORD_AUDIT)).hasSize(1);
        assertThat(mapper.readTree(auditMetadata(RECORD_AUDIT).getFirst()).path("skipped_count").asInt()).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM audit_logs WHERE team_id = ? AND event_type = ? AND organization_id IS NULL
                """, Long.class, teamId, RECORD_AUDIT)).isOne();
        assertThat(fanoutNoticeCount()).isZero();
    }

    @Test
    void allKnownOrganizationsDisabledSuppressesUnresolvedSlotsEvenAfterFlagChangesBeforeReplay() {
        enableFlowFixture();
        replaceAssignments(ratedUser);
        jdbc.update("UPDATE shift_budget_allocations SET period_end = ? WHERE id = ?", SLOT_DATE, allocationId);
        long unresolvedSlot = tx.execute(status -> slots.save(
                ShiftBudgetPublicationGenerationTestFixture.slot(scheduleId, ratedUser).toBuilder()
                        .slotDate(SLOT_DATE.plusDays(1)).build()).getId());
        assertThat(ShiftBudgetPublicationAllocationResolver.resolve(allocations, teamId, SLOT_DATE))
                .hasValueSatisfying(allocation -> assertThat(allocation.getId()).isEqualTo(allocationId));
        assertThat(ShiftBudgetPublicationAllocationResolver.resolve(allocations, teamId, SLOT_DATE.plusDays(1)))
                .isEmpty();
        budgetConfigs.save(BudgetConfigEntity.builder().scopeType("ORGANIZATION")
                .scopeId(organizationId).shiftBudgetEnabled(false).build());
        var event = publicationRequest();
        var key = new ExecutionKey(event.executionId(), scheduleId, GENERATION);
        var interruptedEffects = mock(ShiftBudgetPublicationEffects.class);
        doAnswer(call -> { throw new IllegalStateException("清掃確定後・勤務枠計上前に停止"); })
                .when(interruptedEffects).recordCancellationAudits(event);
        var interrupted = new ShiftBudgetPublicationExecutionService(coordinator, reservedCleanup, reservedRecord,
                interruptedEffects, budget, allocations, rateQueries, feature, hourlyRateApi);

        assertThatThrownBy(() -> interrupted.execute(event)).isInstanceOf(IllegalStateException.class)
                .hasMessage("清掃確定後・勤務枠計上前に停止");
        assertThat(effects.readCommitted(key).slots()).isEmpty();
        var plan = reservedCleanup.executePlanned(key, ignored -> {
            throw new AssertionError("確定済み清掃の機能判定を取り直した");
        });
        assertThat(plan.allKnownOrganizationsDisabled()).isTrue();
        assertThat(plan.slotIds()).containsExactly(slotId, unresolvedSlot);

        jdbc.update("UPDATE budget_configs SET shift_budget_enabled = TRUE WHERE scope_type = 'ORGANIZATION' AND scope_id = ?",
                organizationId);
        assertThat(feature.isEnabled(organizationId)).isTrue();
        var resumed = executionService.execute(event);
        assertThat(resumed.progress()).isEqualTo(Progress.READY);
        assertThat(resumed.committed().slots()).hasSize(2)
                .allSatisfy(slot -> assertThat(slot.result().outcome()).isEqualTo(Outcome.FEATURE_DISABLED));
        assertThat(completionService.complete(event)).isEqualTo(Completion.SUCCEEDED);
        assertThat(completionService.complete(event)).isEqualTo(Completion.SUCCEEDED);
        assertThat(auditMetadata(RECORD_AUDIT)).isEmpty();
        assertThat(fanoutNoticeCount()).isZero();
        assertThat(failureReasons()).isEmpty();
        assertThat(usersRecordedInCurrentGeneration()).isEmpty();
        assertUnchanged();
    }

    private List<String> auditMetadata(String eventType) {
        return jdbc.queryForList("SELECT metadata FROM audit_logs WHERE team_id = ? AND event_type = ?",
                String.class, teamId, eventType);
    }

    private long fanoutNoticeCount() {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM notification_fanout_jobs WHERE notification_type = ?
                    AND source_id = ? AND organization_id = ? AND scope_type = 'ORG_BUDGET_ADMINS' AND scope_ref = ?
                """, Long.class, RATE_NOTICE, scheduleId, organizationId, Long.toString(organizationId));
    }

    private void enableFlowFixture() {
        if (!tableExists("shift_budget_publication_audit_receipts")) {
            apply("db/migration/V291.20261208040000__create_shift_budget_publication_audit_receipts.sql");
        }
        tx.executeWithoutResult(status -> {
            TeamOrgFixtureHelper.insertTeamOrgMembership(em, teamId, organizationId, "ACTIVE",
                    LocalDateTime.of(2026, 6, 1, 0, 0));
            String nonce = UUID.randomUUID().toString();
            ratedUser = users.save(ShiftBudgetPublicationGenerationTestFixture.user(nonce, "rated")).getId();
            unratedUser = users.save(ShiftBudgetPublicationGenerationTestFixture.user(nonce, "unrated")).getId();
            rates.save(ShiftBudgetPublicationGenerationTestFixture.rate(teamId, ratedUser, new BigDecimal("125.00")));
        });
    }

    private ShiftBudgetPublicationRequestedEvent publicationRequest() {
        return new ShiftBudgetPublicationRequestedEvent(UUID.randomUUID(), scheduleId, teamId, GENERATION, ACTOR,
                Instant.parse("2026-12-19T00:00:00Z"));
    }

    private long cancellationAuditCount() {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM shift_budget_publication_audit_receipts
                WHERE shift_schedule_id = ? AND event_type = ?
                """, Long.class, scheduleId, CANCELLATION_AUDIT);
    }

    private OperationKey recordKey(UUID executionId, long userId) {
        return OperationKey.record(executionId, scheduleId, GENERATION, slotId, userId);
    }

    private List<String> failureReasons() {
        return jdbc.queryForList("""
                SELECT JSON_UNQUOTE(JSON_EXTRACT(payload, '$.reason')) FROM shift_budget_failed_events
                WHERE organization_id = ? AND source_id = ? AND event_type = 'CONSUMPTION_RECORD'
                """, String.class, organizationId, scheduleId);
    }

    private long activeReservationCount() {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM shift_publication_reservations WHERE active_shift_schedule_id = ?
                """, Long.class, scheduleId);
    }

    private ShiftBudgetConsumptionService.RecordResult recordReservedConsumption() {
        return budget.recordReservedConsumptionInCurrentTransaction(
                allocationId, scheduleId, slotId, ACTOR, new BigDecimal("100.00"), new BigDecimal("8.00"),
                SLOT_DATE, GENERATION, com.mannschaft.app.budget.dto.ShiftBudgetSlotCorrectionState.EMPTY);
    }

    private long currentGenerationConsumptionCount() {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM shift_budget_consumptions
                WHERE shift_id = ? AND slot_id = ? AND user_id = ? AND publication_generation = ?
                """, Long.class, scheduleId, slotId, ACTOR, GENERATION);
    }

    private void assertUnchanged() {
        assertThat(jdbc.queryForObject("SELECT status FROM shift_budget_consumptions WHERE id = ?",
                String.class, consumptionId)).isEqualTo("PLANNED");
        assertThat(amount()).isEqualByComparingTo(AMOUNT);
    }

    private BigDecimal amount() {
        return jdbc.queryForObject("SELECT consumed_amount FROM shift_budget_allocations WHERE id = ?",
                BigDecimal.class, allocationId);
    }

    private OperationKey key() {
        return OperationKey.cleanup(UUID.randomUUID(), scheduleId, GENERATION);
    }

    private boolean tableExists(String table) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = ?
                """, Long.class, table) != 0;
    }

    private void apply(String script) {
        new ResourceDatabasePopulator(new ClassPathResource(script)).execute(dataSource);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(15, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
