package com.mannschaft.app.shiftbudget;

import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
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
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.mannschaft.app.shiftbudget.ShiftBudgetConsumptionStatus.CONFIRMED;
import static com.mannschaft.app.shiftbudget.ShiftBudgetConsumptionStatus.PLANNED;
import static com.mannschaft.app.shiftbudget.ShiftBudgetPublicationGenerationTestFixture.SLOT_DATE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 公開予約済みの前提で、予算所有の清掃だけを本物の予算TXとMySQLで検証する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("公開清掃の予算TX")
class ShiftBudgetPublicationOwnedCleanupIT extends AbstractMySqlIntegrationTest {
    private static final long GEN = 3L;
    private static final long ACTOR = 9173L;
    private static final long REMOVED_ASSIGNEE = 9174L;
    private static final BigDecimal ROW_AMOUNT = new BigDecimal("800.00");
    private static final LocalDateTime AT = SLOT_DATE.atTime(10, 0);

    @Autowired private TransactionTemplate tx;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ShiftScheduleRepository schedules;
    @Autowired private ShiftSlotRepository slots;
    @Autowired private ShiftBudgetAllocationRepository allocations;
    @Autowired private ShiftBudgetConsumptionRepository consumptions;
    @Autowired private ShiftBudgetMonthlyCloseEventRepository events;
    @Autowired private ShiftBudgetClosePeriodRepository periods;
    @Autowired private ShiftBudgetConsumptionService service;
    @PersistenceContext private EntityManager em;

    private Long scheduleId;
    private Long team;
    private Long enabledOrg;
    private Long disabledOrg;
    private final List<Long> allocationIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        String nonce = UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        tx.executeWithoutResult(status -> {
            enabledOrg = TeamOrgFixtureHelper.insertOrganization(em, "公開清掃対象", "owned-" + nonce);
            disabledOrg = TeamOrgFixtureHelper.insertOrganization(em, "公開清掃対象外", "disabled-" + nonce);
            team = TeamOrgFixtureHelper.insertTeam(em, "公開清掃チーム", "owned-" + nonce);
            var schedule = ShiftBudgetPublicationGenerationTestFixture.schedule(team, ACTOR);
            schedule.publish(ACTOR);
            schedule.setPublicationGeneration(GEN);
            scheduleId = schedules.save(schedule).getId();
        });
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM shift_budget_record_deferrals WHERE shift_id = ?", scheduleId);
        jdbc.update("DELETE FROM shift_budget_consumptions WHERE shift_id = ?", scheduleId);
        for (Long allocationId : allocationIds) {
            jdbc.update("DELETE FROM shift_budget_monthly_close_events WHERE allocation_id = ?", allocationId);
            jdbc.update("DELETE FROM shift_budget_allocations WHERE id = ?", allocationId);
        }
        jdbc.update("DELETE FROM shift_budget_close_periods WHERE organization_id = ?", enabledOrg);
        jdbc.update("DELETE FROM shift_slots WHERE schedule_id = ?", scheduleId);
        jdbc.update("DELETE FROM shift_schedules WHERE id = ?", scheduleId);
        jdbc.update("DELETE FROM teams WHERE id = ?", team);
        jdbc.update("DELETE FROM organizations WHERE id IN (?, ?)", enabledOrg, disabledOrg);
    }

    @Test
    @DisplayName("シフト表を読まずに、機能有効組織の旧世代PLANNEDだけを取り消して割当を減算する")
    void removesOnlyEnabledOlderPlannedWithoutTouchingShiftTables() {
        Fixture fixture = tx.execute(status -> {
            long enabled = allocation(enabledOrg, 4);
            long disabled = allocation(disabledOrg, 1);
            long deletedSlot = slot();
            long remainingSlot = slot();
            long deleted = consumption(enabled, deletedSlot, ACTOR, 1, PLANNED, null);
            long removed = consumption(enabled, remainingSlot, REMOVED_ASSIGNEE, 2, PLANNED, null);
            long current = consumption(enabled, remainingSlot, ACTOR, GEN, PLANNED, null);
            long confirmed = consumption(enabled, slot(), ACTOR, 2, CONFIRMED, null);
            long disabledOld = consumption(disabled, slot(), ACTOR, 2, PLANNED, null);
            em.flush();
            jdbc.update("UPDATE shift_slots SET deleted_at = ? WHERE id = ?", AT, deletedSlot);
            return new Fixture(enabled, disabled, deleted, removed, current, confirmed, disabledOld);
        });

        List<String> statements = new ArrayList<>();
        ShiftBudgetConsumptionService.CancelOutcome result;
        try (var capture = SqlIntentCounter.captureCurrentThread(statements::add)) {
            result = tx.execute(status -> cleanup(Set.of(enabledOrg)));
        }

        assertThat(result.cancelled()).isEqualTo(2);
        assertThat(result.cancelAfterClose()).isZero();
        assertThat(result.deferred()).isZero();
        assertThat(result.cancelledByOrganization()).isEqualTo(Map.of(enabledOrg, 2L));
        assertThat(result.cancelledAllocationOrganizations()).isEqualTo(Map.of(fixture.enabled, enabledOrg));
        assertThat(statements).as("観測した予算書込みのSQLが存在する")
                .anyMatch(sql -> sql.toLowerCase(Locale.ROOT).contains("shift_budget_consumptions"));
        assertThat(statements).as("予約取得後の予算TXは親・枠を読まない")
                .noneMatch(sql -> sql.toLowerCase(Locale.ROOT).matches("(?s).*\\b(shift_schedules|shift_slots)\\b.*"));
        for (long cancelled : List.of(fixture.deleted, fixture.removed)) {
            assertThat(rowStatus(cancelled)).isEqualTo("CANCELLED");
            assertThat(jdbc.queryForObject("SELECT cancel_reason FROM shift_budget_consumptions WHERE id = ?",
                    String.class, cancelled)).isEqualTo("RE_PUBLISHED");
        }
        assertThat(rowStatus(fixture.current)).isEqualTo("PLANNED");
        assertThat(rowStatus(fixture.disabledOld)).isEqualTo("PLANNED");
        assertThat(rowStatus(fixture.confirmed)).isEqualTo("CONFIRMED");
        assertThat(allocatedConsumption(fixture.enabled)).isEqualByComparingTo(ROW_AMOUNT.multiply(BigDecimal.valueOf(2)));
        assertThat(allocatedConsumption(fixture.disabled)).isEqualByComparingTo(ROW_AMOUNT);
    }

    @Test
    @DisplayName("消化IDの並びと無関係に、割当IDを先にしてから消化IDの順にclaimする")
    void claimsInAllocationThenConsumptionOrder() {
        List<Long> expected = tx.execute(status -> {
            long first = allocation(enabledOrg, 2);
            long second = allocation(enabledOrg, 2, 1);
            long firstRow = consumption(first, slot(), ACTOR, 1, PLANNED, null);
            long secondRow = consumption(second, slot(), ACTOR, 1, PLANNED, null);
            long thirdRow = consumption(first, slot(), ACTOR, 1, PLANNED, null);
            long fourthRow = consumption(second, slot(), ACTOR, 1, PLANNED, null);
            return List.of(firstRow, thirdRow, secondRow, fourthRow);
        });

        List<Long> observed = new ArrayList<>();
        try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
            if (!sql.trim().toLowerCase(Locale.ROOT).startsWith("update shift_budget_allocations ")) return;
            // 減算の直前に同じ予算TXの実行済みclaimを読み、割当→消化の順を観測する。
            var added = jdbc.queryForList("SELECT id FROM shift_budget_consumptions "
                    + "WHERE shift_id = ? AND status = 'CANCELLED'", Long.class, scheduleId);
            added.removeAll(observed);
            assertThat(added).hasSize(1);
            observed.add(added.getFirst());
        })) {
            assertThat(tx.execute(status -> cleanup(Set.of(enabledOrg))).cancelled()).isEqualTo(4);
        }
        assertThat(observed).containsExactlyElementsOf(expected);
    }

    @Test
    @DisplayName("同一TXの書込みが見えたあと巻き戻すと、取消状態と減算が両方戻る")
    void rollbackRestoresClaimAndDecrementTogether() {
        long[] fixture = tx.execute(status -> {
            long allocation = allocation(enabledOrg, 1);
            return new long[] {allocation, consumption(allocation, slot(), ACTOR, 1, PLANNED, null)};
        });

        tx.executeWithoutResult(status -> {
            assertThat(cleanup(Set.of(enabledOrg)).cancelled()).isEqualTo(1);
            assertThat(rowStatus(fixture[1])).isEqualTo("CANCELLED");
            assertThat(allocatedConsumption(fixture[0])).isEqualByComparingTo(BigDecimal.ZERO);
            status.setRollbackOnly();
        });

        assertThat(rowStatus(fixture[1])).isEqualTo("PLANNED");
        assertThat(allocatedConsumption(fixture[0])).isEqualByComparingTo(ROW_AMOUNT);
    }

    @Test
    @DisplayName("締め中の旧PLANNEDは減算せず、同じ締めの回収行を一度だけ作る")
    void defersPreparedRowsWithoutClaimingOrDuplicatingRecovery() {
        long[] fixture = tx.execute(status -> {
            long allocation = allocation(enabledOrg, 1);
            UUID period = periods.save(ShiftBudgetClosePeriodEntity.builder().organizationId(enabledOrg)
                    .periodKey("2026-07").periodStart(SLOT_DATE).periodEnd(SLOT_DATE.plusDays(30)).closingDay(31)
                    .build()).getId();
            UUID close = events.save(ShiftBudgetMonthlyCloseEventEntity.builder()
                    .allocationId(allocation).targetMonth("2026-07").closePeriodId(period)
                    .journalDate(SLOT_DATE).state(ShiftBudgetCloseEventState.PREPARED)
                    .origin(ShiftBudgetCloseEventOrigin.CLOSE).actorKind(ShiftBudgetCloseActorKind.BATCH)
                    .lineCount(1).plannedTotal(ROW_AMOUNT).preparedAt(Instant.parse("2026-07-01T01:00:00Z"))
                    .build()).getId();
            return new long[] {allocation, consumption(allocation, slot(), ACTOR, 1, PLANNED, close)};
        });

        for (int i = 0; i < 2; i++) {
            var result = tx.execute(status -> cleanup(Set.of(enabledOrg)));
            assertThat(result.cancelled()).isZero();
            assertThat(result.deferred()).isEqualTo(1);
        }
        assertThat(rowStatus(fixture[1])).isEqualTo("PLANNED");
        assertThat(allocatedConsumption(fixture[0])).isEqualByComparingTo(ROW_AMOUNT);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM shift_budget_record_deferrals WHERE shift_id = ?",
                Long.class, scheduleId)).isEqualTo(1L);
    }

    @Test
    @DisplayName("調停役の予算TXなしでは清掃しない")
    void refusesEntryWithoutOwnedTransaction() {
        assertThatThrownBy(() -> cleanup(Set.of(enabledOrg))).isInstanceOf(IllegalTransactionStateException.class);
    }

    private ShiftBudgetConsumptionService.CancelOutcome cleanup(Set<Long> organizations) {
        return service.cancelReservedOldPlannedInCurrentTransaction(scheduleId, GEN, organizations);
    }

    private long allocation(long organization, int rows) {
        return allocation(organization, rows, 0);
    }

    private long allocation(long organization, int rows, int monthOffset) {
        var periodStart = SLOT_DATE.plusMonths(monthOffset);
        var allocation = ShiftBudgetPublicationGenerationTestFixture.allocation(organization, team, ACTOR)
                .toBuilder().periodStart(periodStart).periodEnd(periodStart.withDayOfMonth(periodStart.lengthOfMonth()))
                .consumedAmount(ROW_AMOUNT.multiply(BigDecimal.valueOf(rows))).build();
        long id = allocations.save(allocation).getId();
        allocationIds.add(id);
        return id;
    }

    private long slot() {
        return slots.save(ShiftBudgetPublicationGenerationTestFixture.slot(scheduleId, ACTOR)).getId();
    }

    private long consumption(long allocation, long slot, long assignee, long generation,
                             ShiftBudgetConsumptionStatus status, UUID closeEventId) {
        return consumptions.save(ShiftBudgetConsumptionEntity.builder()
                .allocationId(allocation).shiftId(scheduleId).slotId(slot).userId(assignee)
                .publicationGeneration(generation).workDate(SLOT_DATE).hourlyRateSnapshot(new BigDecimal("100.00"))
                .hours(new BigDecimal("8.00")).amount(ROW_AMOUNT).currency("JPY").status(status)
                .recordedAt(AT).confirmedAt(status == CONFIRMED ? AT : null).closeEventId(closeEventId)
                .build()).getId();
    }

    private String rowStatus(long id) {
        return jdbc.queryForObject("SELECT status FROM shift_budget_consumptions WHERE id = ?", String.class, id);
    }

    private BigDecimal allocatedConsumption(long allocation) {
        return jdbc.queryForObject("SELECT consumed_amount FROM shift_budget_allocations WHERE id = ?",
                BigDecimal.class, allocation);
    }

    private record Fixture(long enabled, long disabled, long deleted, long removed, long current, long confirmed,
                           long disabledOld) {}
}
