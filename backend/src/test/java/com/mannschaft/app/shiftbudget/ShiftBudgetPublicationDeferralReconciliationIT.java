package com.mannschaft.app.shiftbudget;

import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetClosePeriodEntity;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetConsumptionEntity;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetMonthlyCloseEventEntity;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetClosePeriodRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetMonthlyCloseEventRepository;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService.ReservedAssignee;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationCoordinator;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.ExecutionKey;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationCleanup;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationCleanup.DeferralOrganizationSelection;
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
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

import static com.mannschaft.app.shiftbudget.ShiftBudgetConsumptionStatus.CONFIRMED;
import static com.mannschaft.app.shiftbudget.ShiftBudgetConsumptionStatus.PLANNED;
import static com.mannschaft.app.shiftbudget.ShiftBudgetPublicationGenerationTestFixture.SLOT_DATE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ShiftBudgetPublicationDeferralReconciliationIT extends AbstractMySqlIntegrationTest {
    private static final long GENERATION = 7;
    private static final long ASSIGNED = 80761;
    private static final BigDecimal AMOUNT = new BigDecimal("800.00");

    @Autowired private TransactionTemplate tx;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ShiftScheduleRepository schedules;
    @Autowired private ShiftSlotRepository slots;
    @Autowired private ShiftBudgetAllocationRepository allocations;
    @Autowired private ShiftBudgetClosePeriodRepository periods;
    @Autowired private ShiftBudgetMonthlyCloseEventRepository events;
    @Autowired private ShiftBudgetConsumptionRepository consumptions;
    @Autowired private ShiftBudgetConsumptionService service;
    @Autowired private ShiftBudgetPublicationCoordinator coordinator;
    @Autowired private ShiftBudgetReservedPublicationCleanup cleanup;
    @Autowired private DataSource dataSource;
    @PersistenceContext private EntityManager em;

    private Long organization;
    private Long team;
    private Long schedule;
    private Long slot;
    private Long allocation;
    private UUID closePeriod;
    private UUID closeEvent;
    private boolean ownJournal;

    @BeforeEach
    void setUp() {
        String slug = "reconcile-" + UUID.randomUUID().toString().substring(0, 16);
        tx.executeWithoutResult(status -> {
            organization = TeamOrgFixtureHelper.insertOrganization(em, "遅延整合組織", slug);
            team = TeamOrgFixtureHelper.insertTeam(em, "遅延整合チーム", slug);
            var current = ShiftBudgetPublicationGenerationTestFixture.schedule(team, ASSIGNED);
            current.publish(ASSIGNED);
            current.setPublicationGeneration(GENERATION);
            schedule = schedules.save(current).getId();
            slot = slots.save(ShiftBudgetPublicationGenerationTestFixture.slot(schedule, ASSIGNED)).getId();
            allocation = allocations.save(ShiftBudgetPublicationGenerationTestFixture.allocation(organization, team, ASSIGNED)
                    .toBuilder().allocatedAmount(new BigDecimal("3000.00"))
                    .consumedAmount(AMOUNT.multiply(BigDecimal.valueOf(6))).confirmedAmount(AMOUNT).build()).getId();
            closePeriod = periods.save(ShiftBudgetClosePeriodEntity.builder().organizationId(organization)
                    .periodKey("2026-07").periodStart(SLOT_DATE).periodEnd(SLOT_DATE.plusDays(30)).closingDay(31)
                    .build()).getId();
            closeEvent = events.save(ShiftBudgetMonthlyCloseEventEntity.builder().allocationId(allocation)
                    .targetMonth("2026-07").closePeriodId(closePeriod).journalDate(SLOT_DATE)
                    .state(ShiftBudgetCloseEventState.PREPARED).origin(ShiftBudgetCloseEventOrigin.CLOSE)
                    .actorKind(ShiftBudgetCloseActorKind.BATCH).lineCount(1).plannedTotal(AMOUNT)
                    .preparedAt(Instant.parse("2026-07-01T01:00:00Z")).build()).getId();
        });
    }

    @AfterEach
    void cleanUp() {
        if (ownJournal) {
            jdbc.update("DELETE FROM shift_budget_publication_operations WHERE shift_schedule_id = ?", schedule);
            jdbc.update("DELETE FROM shift_budget_publication_executions WHERE shift_schedule_id = ?", schedule);
            apply("db/rollback/V304.20261208044533_rollback.sql");
        }
        if (tableExists("shift_publication_reservations")) {
            jdbc.update("DELETE FROM shift_publication_reservations WHERE shift_schedule_id = ?", schedule);
        }
        jdbc.update("DELETE FROM shift_budget_failed_events WHERE organization_id = ? AND source_id = ?",
                organization, allocation);
        jdbc.update("DELETE FROM shift_budget_record_deferrals WHERE shift_id = ?", schedule);
        jdbc.update("DELETE FROM shift_budget_consumptions WHERE shift_id = ?", schedule);
        jdbc.update("DELETE FROM shift_budget_monthly_close_events WHERE id = UUID_TO_BIN(?)", closeEvent.toString());
        jdbc.update("DELETE FROM shift_budget_close_periods WHERE id = UUID_TO_BIN(?)", closePeriod.toString());
        jdbc.update("DELETE FROM shift_budget_allocations WHERE id = ?", allocation);
        jdbc.update("DELETE FROM shift_slots WHERE schedule_id = ?", schedule);
        jdbc.update("DELETE FROM shift_schedules WHERE id = ?", schedule);
        jdbc.update("DELETE FROM teams WHERE id = ?", team);
        jdbc.update("DELETE FROM organizations WHERE id = ?", organization);
    }

    @Test
    void reservedOwnerReconcilesSameGenerationAndRollsBackCorrectionAndDeferralTogether() {
        long[] rows = tx.execute(status -> seedRows());
        assertThatThrownBy(this::reconcile).isInstanceOf(IllegalTransactionStateException.class);
        tx.executeWithoutResult(status -> {
            assertThat(reconcile().cancelled()).isEqualTo(2);
            assertThat(correctionCount()).isOne();
            assertThat(deferralCount()).isOne();
            status.setRollbackOnly();
        });
        assertThat(statusOf(rows[1])).isEqualTo("PLANNED");
        assertThat(correctionCount()).isZero();
        assertThat(deferralCount()).isZero();
        assertThat(balance()).isEqualByComparingTo("4800.00");

        var outcome = tx.execute(status -> reconcile());
        assertThat(outcome.cancelled()).isEqualTo(2);
        assertThat(outcome.deferred()).isOne();
        assertThat(outcome.cancelAfterClose()).isOne();
        assertThat(outcome.cancelledByOrganization()).containsEntry(organization, 2L);
        assertThat(statusOf(rows[0])).isEqualTo("PLANNED");
        assertThat(statusOf(rows[1])).isEqualTo("CANCELLED");
        assertThat(statusOf(rows[2])).isEqualTo("CANCELLED");
        assertThat(statusOf(rows[3])).isEqualTo("CONFIRMED");
        assertThat(statusOf(rows[4])).isEqualTo("PLANNED");
        assertThat(statusOf(rows[5])).isEqualTo("PLANNED");
        assertThat(jdbc.queryForObject("SELECT cancel_reason FROM shift_budget_consumptions WHERE id = ?",
                String.class, rows[1])).isEqualTo("USER_UNASSIGNED");
        assertThat(jdbc.queryForObject("SELECT cancel_reason FROM shift_budget_consumptions WHERE id = ?",
                String.class, rows[2])).isEqualTo("RE_PUBLISHED");
        assertThat(correctionCount()).isOne();
        assertThat(deferralCount()).isOne();
        assertThat(balance()).isEqualByComparingTo("3200.00");
    }

    @Test
    void cleanupReplayRetainsReconciliationAndProtectsNewAssignmentsOutsideFrozenRecordingPlan() {
        initializePublicationSchema();
        tx.executeWithoutResult(status -> seedRows());
        var key = new ExecutionKey(UUID.randomUUID(), schedule, GENERATION);
        assertThatThrownBy(() -> cleanup.executePlannedDeferral(key, planned -> {
            assertThat(planned).extracting(input -> input.slotId()).containsExactly(slot);
            throw new IllegalStateException("対象固定後・整合取消前に停止");
        })).isInstanceOf(IllegalStateException.class).hasMessage("対象固定後・整合取消前に停止");
        coordinator.recover(Instant.now().plusSeconds(60), 100);
        long laterSlot = tx.execute(status -> slots.save(
                ShiftBudgetPublicationGenerationTestFixture.slot(schedule, ASSIGNED + 8)).getId());
        long laterRow = tx.execute(status -> seed(laterSlot, ASSIGNED + 8, GENERATION, PLANNED, null));
        jdbc.update("UPDATE shift_budget_allocations SET consumed_amount = 5600 WHERE id = ?", allocation);

        var first = cleanup.executePlannedDeferral(key, planned -> {
            assertThat(planned).extracting(input -> input.slotId()).containsExactly(slot);
            return new DeferralOrganizationSelection(Set.of(), Set.of(organization));
        });
        assertThat(first.planned().slotIds()).containsExactly(slot);
        assertThat(first.planned().allKnownOrganizationsDisabled()).isFalse();
        assertThat(first.planned().cleanup().cancellation().cancelled()).isZero();
        var reconciled = first.reconciliation().orElseThrow();
        assertThat(reconciled.cancellation().cancelled()).isEqualTo(2);
        assertThat(reconciled.cancellation().deferred()).isOne();
        assertThat(reconciled.cancellation().cancelAfterClose()).isOne();
        assertThat(reconciled.firstThresholdAmounts()).containsOnlyKeys(allocation);
        assertThat(reconciled.firstThresholdAmounts().get(allocation)).containsOnlyKeys(80, 100, 120);
        assertThat(reconciled.firstThresholdAmounts().get(allocation).values())
                .allSatisfy(amount -> assertThat(amount).isEqualByComparingTo("4000"));
        assertThat(statusOf(laterRow)).isEqualTo("PLANNED");
        assertThat(correctionCount()).isOne();
        assertThat(deferralCount()).isOne();

        jdbc.update("UPDATE shift_budget_allocations SET consumed_amount = 1000 WHERE id = ?", allocation);
        assertThat(cleanup.executePlannedDeferral(key, ignored -> {
            throw new AssertionError("確定済みの清掃結果を再計算した");
        })).isEqualTo(first);
        assertThat(balance()).isEqualByComparingTo("1000");
        assertThat(correctionCount()).isOne();
        assertThat(deferralCount()).isOne();
    }

    private void initializePublicationSchema() {
        if (jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.table_constraints
                WHERE constraint_schema = DATABASE() AND table_name = 'shift_publication_reservations'
                  AND constraint_name = 'uq_shift_publication_reservations_active_schedule_id'
                """, Integer.class) == 0) {
            if (tableExists("shift_publication_reservations")) {
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM shift_publication_reservations", Long.class)).isZero();
                jdbc.execute("DROP TABLE shift_publication_reservations");
            }
            apply("db/migration/V290.20261208044200__create_shift_publication_reservations.sql");
        }
        if (!tableExists("shift_budget_publication_operations")) {
            apply("db/migration/V304.20261208044533__create_shift_budget_publication_operations.sql");
            ownJournal = true;
        }
    }

    private boolean tableExists(String table) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = ?
                """, Long.class, table) > 0;
    }

    private void apply(String script) {
        new ResourceDatabasePopulator(new ClassPathResource(script)).execute(dataSource);
    }

    private long[] seedRows() {
        return new long[] {
                seed(ASSIGNED, GENERATION, PLANNED, null),
                seed(ASSIGNED + 1, GENERATION, PLANNED, null),
                seed(ASSIGNED + 2, GENERATION - 1, PLANNED, null),
                seed(ASSIGNED + 3, GENERATION, CONFIRMED, null),
                seed(ASSIGNED + 4, GENERATION, PLANNED, closeEvent),
                seed(ASSIGNED + 5, GENERATION + 1, PLANNED, null)
        };
    }

    private long seed(long user, long generation, ShiftBudgetConsumptionStatus status, UUID event) {
        return seed(slot, user, generation, status, event);
    }

    private long seed(long slotId, long user, long generation, ShiftBudgetConsumptionStatus status, UUID event) {
        return consumptions.save(ShiftBudgetConsumptionEntity.builder()
                .allocationId(allocation).shiftId(schedule).slotId(slotId).userId(user).publicationGeneration(generation)
                .workDate(SLOT_DATE).hourlyRateSnapshot(new BigDecimal("100.00")).hours(new BigDecimal("8.00"))
                .amount(AMOUNT).currency("JPY").status(status).recordedAt(SLOT_DATE.atTime(10, 0))
                .confirmedAt(status == CONFIRMED ? SLOT_DATE.atTime(11, 0) : null).closeEventId(event).build())
                .getId();
    }

    private ShiftBudgetConsumptionService.CancelOutcome reconcile() {
        return service.cancelReservedDeferralInCurrentTransaction(schedule, GENERATION, Set.of(organization),
                Set.of(new ReservedAssignee(slot, ASSIGNED)), com.mannschaft.app.budget.dto.ShiftBudgetSlotCorrectionState.EMPTY);
    }

    private long correctionCount() {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM shift_budget_failed_events WHERE organization_id = ? AND source_id = ?
                  AND event_type = 'MONTHLY_CLOSE' AND JSON_UNQUOTE(JSON_EXTRACT(payload, '$.operation')) = 'CANCEL_AFTER_CLOSE'
                """, Long.class, organization, allocation);
    }

    private long deferralCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM shift_budget_record_deferrals WHERE shift_id = ?",
                Long.class, schedule);
    }

    private String statusOf(long row) {
        return jdbc.queryForObject("SELECT status FROM shift_budget_consumptions WHERE id = ?", String.class, row);
    }

    private BigDecimal balance() {
        return jdbc.queryForObject("SELECT consumed_amount FROM shift_budget_allocations WHERE id = ?",
                BigDecimal.class, allocation);
    }
}
