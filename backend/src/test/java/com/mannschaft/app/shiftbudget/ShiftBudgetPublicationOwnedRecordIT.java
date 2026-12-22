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
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService.RecordResult;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService.ReservedConsumptionInput;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService.ReservedSlotConsumption;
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
import java.util.UUID;

import static com.mannschaft.app.shiftbudget.ShiftBudgetConsumptionStatus.CONFIRMED;
import static com.mannschaft.app.shiftbudget.ShiftBudgetConsumptionStatus.PLANNED;
import static com.mannschaft.app.shiftbudget.ShiftBudgetPublicationGenerationTestFixture.SLOT_DATE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("予約済み消化の予算TX")
class ShiftBudgetPublicationOwnedRecordIT extends AbstractMySqlIntegrationTest {
    private static final long GENERATION = 3L;
    private static final long WORKER = 9173L;
    private static final long OTHER_WORKER = 918337103L;
    private static final BigDecimal RATE = new BigDecimal("100.00");
    private static final BigDecimal NEW_RATE = new BigDecimal("175.00");
    private static final BigDecimal HOURS = new BigDecimal("8.00");
    private static final BigDecimal ORIGINAL_AMOUNT = new BigDecimal("800.00");
    private static final BigDecimal NEW_AMOUNT = new BigDecimal("1400.00");
    private static final LocalDateTime AT = SLOT_DATE.atTime(10, 0);

    @Autowired private TransactionTemplate tx;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ShiftScheduleRepository schedules;
    @Autowired private ShiftSlotRepository slots;
    @Autowired private ShiftBudgetAllocationRepository allocations;
    @Autowired private ShiftBudgetClosePeriodRepository periods;
    @Autowired private ShiftBudgetMonthlyCloseEventRepository events;
    @Autowired private ShiftBudgetConsumptionRepository consumptions;
    @Autowired private ShiftBudgetConsumptionService service;
    @PersistenceContext private EntityManager em;

    private Long scheduleId;
    private Long slotId;
    private Long teamId;
    private Long orgId;
    private final List<Long> allocationIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        String nonce = UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        tx.executeWithoutResult(status -> {
            orgId = TeamOrgFixtureHelper.insertOrganization(em, "予約単一記録組織", "record-" + nonce);
            teamId = TeamOrgFixtureHelper.insertTeam(em, "予約単一記録チーム", "record-" + nonce);
            var schedule = ShiftBudgetPublicationGenerationTestFixture.schedule(teamId, WORKER);
            schedule.publish(WORKER);
            schedule.setPublicationGeneration(GENERATION);
            scheduleId = schedules.save(schedule).getId();
            slotId = slots.save(ShiftBudgetPublicationGenerationTestFixture.slot(scheduleId, WORKER)).getId();
        });
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM shift_budget_record_deferrals WHERE shift_id = ?", scheduleId);
        jdbc.update("DELETE FROM shift_budget_consumptions WHERE shift_id = ?", scheduleId);
        for (Long allocation : allocationIds) {
            jdbc.update("DELETE FROM shift_budget_monthly_close_events WHERE allocation_id = ?", allocation);
            jdbc.update("DELETE FROM shift_budget_allocations WHERE id = ?", allocation);
        }
        jdbc.update("DELETE FROM shift_budget_close_periods WHERE organization_id = ?", orgId);
        jdbc.update("DELETE FROM shift_slots WHERE schedule_id = ?", scheduleId);
        jdbc.update("DELETE FROM shift_schedules WHERE id = ?", scheduleId);
        jdbc.update("DELETE FROM teams WHERE id = ?", teamId);
        jdbc.update("DELETE FROM organizations WHERE id = ?", orgId);
    }

    @Test
    @DisplayName("親や勤務枠を読まず初回を記録し、同内容を再送しても加算は一度")
    void writesOnceWithoutShiftSqlAndIgnoresSameContent() {
        long allocation = tx.execute(status -> allocation(BigDecimal.ZERO, 0));
        List<String> statements = new ArrayList<>();
        try (var capture = SqlIntentCounter.captureCurrentThread(statements::add)) {
            assertThat(recordInOwnerTx(allocation, RATE)).isEqualTo(RecordResult.RECORDED);
            assertThat(recordInOwnerTx(allocation, new BigDecimal("100.0")))
                    .isEqualTo(RecordResult.UNCHANGED);
        }

        assertThat(statements).as("予算側の実INSERTを観測する")
                .anyMatch(sql -> sql.toLowerCase(Locale.ROOT).contains("insert into shift_budget_consumptions"));
        assertThat(statements).as("予約後の予算TXはシフト親・枠・時給表を参照しない")
                .noneMatch(sql -> sql.toLowerCase(Locale.ROOT)
                        .matches("(?s).*\\b(shift_schedules|shift_slots|shift_hourly_rates)\\b.*"));
        assertThat(statuses()).containsExactly("PLANNED");
        assertThat(balance(allocation)).isEqualByComparingTo(ORIGINAL_AMOUNT);
        assertThat(plannedAmount()).isEqualByComparingTo(ORIGINAL_AMOUNT);
    }

    @Test
    @DisplayName("同世代の差替えで、旧取消・減算・新行・加算を外側の予算TXでまとめて巻き戻せる")
    void replacementRollsBackThenCommitsAllFourWrites() {
        long[] fixture = tx.execute(status -> {
            long prior = allocation(ORIGINAL_AMOUNT, 0);
            long target = allocation(BigDecimal.ZERO, 1);
            seed(prior, PLANNED, null);
            return new long[] {prior, target};
        });

        tx.executeWithoutResult(status -> {
            assertThat(record(fixture[1], NEW_RATE)).isEqualTo(RecordResult.RECORDED);
            assertReplacement(fixture);
            status.setRollbackOnly();
        });
        assertThat(statuses()).as("旧PLANNEDの取消も新行INSERTも巻き戻る").containsExactly("PLANNED");
        assertThat(plannedAmount()).isEqualByComparingTo(ORIGINAL_AMOUNT);
        assertThat(balance(fixture[0])).isEqualByComparingTo(ORIGINAL_AMOUNT);
        assertThat(balance(fixture[1])).isEqualByComparingTo(BigDecimal.ZERO);

        assertThat(recordInOwnerTx(fixture[1], NEW_RATE)).isEqualTo(RecordResult.RECORDED);
        assertReplacement(fixture);
    }

    @Test
    @DisplayName("CONFIRMEDには一切触れず、新しい割当へ計上しない")
    void preservesConfirmedRows() {
        long[] fixture = tx.execute(status -> {
            long prior = allocation(ORIGINAL_AMOUNT, 0);
            long target = allocation(BigDecimal.ZERO, 1);
            seed(prior, CONFIRMED, null);
            return new long[] {prior, target};
        });

        assertThat(recordInOwnerTx(fixture[1], NEW_RATE)).isEqualTo(RecordResult.SKIPPED_COUNTED);
        assertThat(statuses()).containsExactly("CONFIRMED");
        assertThat(balance(fixture[0])).isEqualByComparingTo(ORIGINAL_AMOUNT);
        assertThat(balance(fixture[1])).isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    @DisplayName("旧行にPREPAREDの印があれば、差替えと減算をせず一つの回収行へ遅延する")
    void defersForMarkedPriorRowWithoutChangingEitherBalance() {
        long[] fixture = tx.execute(status -> {
            long prior = allocation(ORIGINAL_AMOUNT, 0);
            long target = allocation(BigDecimal.ZERO, 1);
            seed(prior, PLANNED, prepared(prior, 1));
            return new long[] {prior, target};
        });

        for (int attempt = 0; attempt < 2; attempt++) {
            assertThat(recordInOwnerTx(fixture[1], NEW_RATE)).isEqualTo(RecordResult.DEFERRED);
        }
        assertThat(statuses()).containsExactly("PLANNED");
        assertThat(balance(fixture[0])).isEqualByComparingTo(ORIGINAL_AMOUNT);
        assertThat(balance(fixture[1])).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(deferredRows()).isEqualTo(1);
    }

    @Test
    @DisplayName("新規計上先期間のPREPAREDなら遅延、CLOSEDなら記録を見送る")
    void defersPreparedTargetAndSkipsClosedTarget() {
        long allocation = tx.execute(status -> allocation(BigDecimal.ZERO, 0));
        UUID close = tx.execute(status -> prepared(allocation, 0));

        assertThat(recordInOwnerTx(allocation, RATE)).isEqualTo(RecordResult.DEFERRED);
        assertThat(deferredRows()).isEqualTo(1);
        tx.executeWithoutResult(status -> events.findById(close).orElseThrow().markClosed(1L));
        assertThat(recordInOwnerTx(allocation, RATE)).isEqualTo(RecordResult.SKIPPED_CLOSED);
        assertThat(statuses()).isEmpty();
        assertThat(balance(allocation)).isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    @DisplayName("不正な時給は取消・減算・INSERT・加算をいずれも行わない")
    void rejectsNonPositiveHourlyRateBeforeWriting() {
        long allocation = tx.execute(status -> {
            long id = allocation(ORIGINAL_AMOUNT, 0);
            seed(id, PLANNED, null);
            return id;
        });

        assertThatThrownBy(() -> recordInOwnerTx(allocation, BigDecimal.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(statuses()).containsExactly("PLANNED");
        assertThat(plannedAmount()).isEqualByComparingTo(ORIGINAL_AMOUNT);
        assertThat(balance(allocation)).isEqualByComparingTo(ORIGINAL_AMOUNT);
    }

    @Test
    @DisplayName("調停役の予算TXがない呼出しを拒否する")
    void refusesEntryWithoutOwnedTransaction() {
        long allocation = tx.execute(status -> allocation(BigDecimal.ZERO, 0));
        assertThatThrownBy(() -> record(allocation, RATE)).isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> recordSlot(allocation, List.of(new ReservedConsumptionInput(WORKER, RATE))))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThat(statuses()).isEmpty();
    }

    @Test
    @DisplayName("保存済みの二人分の計上先を一度ずつ確保し、同内容を再送しても二重計上しない")
    void recordsTwoRetainedAssigneesWithOneAllocationLockSet() {
        jdbc.update("UPDATE shift_slots SET assigned_user_ids = JSON_ARRAY(?, ?), required_count = 2 WHERE id = ?",
                WORKER, OTHER_WORKER, slotId);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE id IN (?, ?)", Long.class,
                WORKER, OTHER_WORKER)).isZero();
        long[] fixture = tx.execute(status -> {
            long lower = allocation(ORIGINAL_AMOUNT, 0);
            long target = allocation(BigDecimal.ZERO, 1);
            long higher = allocation(ORIGINAL_AMOUNT, 2);
            seed(higher, WORKER, GENERATION, PLANNED, null);
            seed(lower, OTHER_WORKER, GENERATION, PLANNED, null);
            return new long[] {lower, target, higher};
        });
        List<ReservedConsumptionInput> inputs = List.of(
                new ReservedConsumptionInput(OTHER_WORKER, RATE),
                new ReservedConsumptionInput(WORKER, NEW_RATE));

        List<String> statements = new ArrayList<>();
        try (var capture = SqlIntentCounter.captureCurrentThread(statements::add)) {
            ReservedSlotConsumption result = tx.execute(status -> recordSlot(fixture[1], inputs));
            assertThat(result.recordCounts()).isEqualTo(Map.of(RecordResult.RECORDED, 2));
        }
        assertThat(statements.stream().map(sql -> sql.toLowerCase(Locale.ROOT))
                .filter(sql -> sql.contains("from shift_budget_allocations") && sql.contains("for update")
                        && !sql.contains("select consumed_amount from")))
                .hasSize(3);
        ReservedSlotConsumption replay = tx.execute(status -> recordSlot(fixture[1], inputs));
        assertThat(replay.recordCounts()).isEqualTo(Map.of(RecordResult.UNCHANGED, 2));
        assertThat(replay.firstThresholdAmounts()).isEmpty();
        assertThat(statuses()).containsExactly("CANCELLED", "CANCELLED", "PLANNED", "PLANNED");
        assertThat(balance(fixture[0])).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(balance(fixture[1])).isEqualByComparingTo(NEW_AMOUNT.add(ORIGINAL_AMOUNT));
        assertThat(balance(fixture[2])).isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    @DisplayName("後続の担当者で旧世代行が見つかると、先行担当者の記録と加算も巻き戻る")
    void rollsBackEarlierAssigneeWhenLaterWriteFails() {
        long[] fixture = tx.execute(status -> {
            long target = allocation(BigDecimal.ZERO, 0);
            long prior = allocation(ORIGINAL_AMOUNT, 1);
            seed(prior, OTHER_WORKER, GENERATION - 1, PLANNED, null);
            return new long[] {target, prior};
        });
        List<ReservedConsumptionInput> inputs = List.of(
                new ReservedConsumptionInput(WORKER, RATE),
                new ReservedConsumptionInput(OTHER_WORKER, RATE));

        List<String> statements = new ArrayList<>();
        try (var capture = SqlIntentCounter.captureCurrentThread(statements::add)) {
            assertThatThrownBy(() -> tx.execute(status -> recordSlot(fixture[0], inputs)))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("Old planned consumption remains");
        }
        assertThat(statements).anyMatch(sql -> sql.toLowerCase(Locale.ROOT)
                .contains("insert into shift_budget_consumptions"));
        assertThat(statuses()).containsExactly("PLANNED");
        assertThat(balance(fixture[0])).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(balance(fixture[1])).isEqualByComparingTo(ORIGINAL_AMOUNT);
    }

    @Test
    @DisplayName("締め待ちと計上済みを枠の結果別件数に集約する")
    void countsDeferredAndAlreadyCountedWithoutWritingNewConsumption() {
        long[] fixture = tx.execute(status -> {
            long target = allocation(BigDecimal.ZERO, 0);
            long prior = allocation(ORIGINAL_AMOUNT, 1);
            prepared(target, 0);
            seed(prior, OTHER_WORKER, GENERATION, CONFIRMED, null);
            return new long[] {target, prior};
        });
        List<ReservedConsumptionInput> inputs = List.of(
                new ReservedConsumptionInput(WORKER, RATE),
                new ReservedConsumptionInput(OTHER_WORKER, RATE));

        ReservedSlotConsumption result = tx.execute(status -> recordSlot(fixture[0], inputs));
        assertThat(result.recordCounts()).isEqualTo(Map.of(RecordResult.DEFERRED, 1, RecordResult.SKIPPED_COUNTED, 1));
        assertThat(result.firstThresholdAmounts()).isEmpty();
        assertThat(statuses()).containsExactly("CONFIRMED");
        assertThat(balance(fixture[0])).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(balance(fixture[1])).isEqualByComparingTo(ORIGINAL_AMOUNT);
        assertThat(deferredRows()).isEqualTo(1);
    }

    @Test
    @DisplayName("先行計上で閾値を越えた後に差替えで下がっても最初の消化額を保持する")
    void observesThresholdBeforeLaterReplacementLowersTheBalance() {
        long allocation = tx.execute(status -> {
            long target = allocation(ORIGINAL_AMOUNT, 0);
            seed(target, WORKER, GENERATION, PLANNED, null);
            return target;
        });
        jdbc.update("UPDATE shift_budget_allocations SET allocated_amount = 1000.00 WHERE id = ?", allocation);
        List<ReservedConsumptionInput> inputs = List.of(
                new ReservedConsumptionInput(OTHER_WORKER, RATE),
                new ReservedConsumptionInput(WORKER, BigDecimal.ONE));

        ReservedSlotConsumption result = tx.execute(status -> recordSlot(allocation, inputs));
        assertThat(result.recordCounts()).isEqualTo(Map.of(RecordResult.RECORDED, 2));
        assertThat(result.firstThresholdAmounts()).containsOnlyKeys(80, 100, 120);
        assertThat(result.firstThresholdAmounts().values())
                .allSatisfy(amount -> assertThat(amount).isEqualByComparingTo("1600.00"));
        assertThat(balance(allocation)).isEqualByComparingTo("808.00");
    }

    @Test
    @DisplayName("予算ゼロで消化が発生したときの100%と120%だけを保持する")
    void observesExistingZeroBudgetRule() {
        long allocation = tx.execute(status -> allocation(BigDecimal.ZERO, 0));
        jdbc.update("UPDATE shift_budget_allocations SET allocated_amount = 0 WHERE id = ?", allocation);
        List<ReservedConsumptionInput> inputs = List.of(new ReservedConsumptionInput(WORKER, RATE));

        ReservedSlotConsumption result = tx.execute(status -> recordSlot(allocation, inputs));
        assertThat(result.firstThresholdAmounts()).containsOnlyKeys(100, 120);
        assertThat(result.firstThresholdAmounts().values())
                .allSatisfy(amount -> assertThat(amount).isEqualByComparingTo(ORIGINAL_AMOUNT));
    }

    private RecordResult recordInOwnerTx(long allocation, BigDecimal hourlyRate) {
        return tx.execute(status -> record(allocation, hourlyRate));
    }

    /** 予約済みの日時・世代を、調停役の予算TXで渡す。予約の実装とその取得結果は本試験の対象外。 */
    private RecordResult record(long allocation, BigDecimal hourlyRate) {
        return service.recordReservedConsumptionInCurrentTransaction(allocation, scheduleId, slotId, WORKER,
                hourlyRate, HOURS, SLOT_DATE, GENERATION, com.mannschaft.app.budget.dto.ShiftBudgetSlotCorrectionState.EMPTY);
    }

    private ReservedSlotConsumption recordSlot(long allocation, List<ReservedConsumptionInput> inputs) {
        return service.recordReservedSlotInCurrentTransaction(allocation, scheduleId, slotId, HOURS, SLOT_DATE,
                GENERATION, inputs, com.mannschaft.app.budget.dto.ShiftBudgetSlotCorrectionState.EMPTY, BigDecimal.ZERO);
    }

    private long allocation(BigDecimal consumed, int categoryOffset) {
        var value = ShiftBudgetPublicationGenerationTestFixture.allocation(orgId, teamId, WORKER).toBuilder()
                .budgetCategoryId(9179L + categoryOffset).consumedAmount(consumed).build();
        long id = allocations.save(value).getId();
        allocationIds.add(id);
        return id;
    }

    private void seed(long allocation, ShiftBudgetConsumptionStatus state, UUID event) {
        seed(allocation, WORKER, GENERATION, state, event);
    }

    private void seed(long allocation, long userId, long generation, ShiftBudgetConsumptionStatus state, UUID event) {
        consumptions.save(ShiftBudgetConsumptionEntity.builder()
                .allocationId(allocation).shiftId(scheduleId).slotId(slotId).userId(userId)
                .publicationGeneration(generation).workDate(SLOT_DATE).hourlyRateSnapshot(RATE)
                .hours(HOURS).amount(ORIGINAL_AMOUNT).currency("JPY").status(state).recordedAt(AT)
                .confirmedAt(state == CONFIRMED ? AT : null).closeEventId(event).build());
    }

    private UUID prepared(long allocation, int plannedRows) {
        UUID period = periods.save(ShiftBudgetClosePeriodEntity.builder().organizationId(orgId)
                .periodKey("2026-07").periodStart(SLOT_DATE).periodEnd(SLOT_DATE.plusDays(30)).closingDay(31)
                .build()).getId();
        return events.save(ShiftBudgetMonthlyCloseEventEntity.builder()
                .allocationId(allocation).targetMonth("2026-07").closePeriodId(period)
                .journalDate(SLOT_DATE).state(ShiftBudgetCloseEventState.PREPARED)
                .origin(ShiftBudgetCloseEventOrigin.CLOSE).actorKind(ShiftBudgetCloseActorKind.BATCH)
                .lineCount(plannedRows).plannedTotal(ORIGINAL_AMOUNT.multiply(BigDecimal.valueOf(plannedRows)))
                .preparedAt(Instant.parse("2026-07-01T01:00:00Z"))
                .build()).getId();
    }

    private void assertReplacement(long[] fixture) {
        assertThat(statuses()).containsExactly("CANCELLED", "PLANNED");
        assertThat(jdbc.queryForObject("SELECT cancel_reason FROM shift_budget_consumptions "
                + "WHERE shift_id = ? AND status = 'CANCELLED'", String.class, scheduleId)).isEqualTo("RE_PUBLISHED");
        assertThat(plannedAmount()).isEqualByComparingTo(NEW_AMOUNT);
        assertThat(balance(fixture[0])).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(balance(fixture[1])).isEqualByComparingTo(NEW_AMOUNT);
    }

    private List<String> statuses() {
        return jdbc.queryForList("SELECT status FROM shift_budget_consumptions WHERE shift_id = ? ORDER BY id",
                String.class, scheduleId);
    }

    private BigDecimal plannedAmount() {
        return jdbc.queryForObject("SELECT amount FROM shift_budget_consumptions WHERE shift_id = ? AND status = 'PLANNED'",
                BigDecimal.class, scheduleId);
    }

    private BigDecimal balance(long allocation) {
        return jdbc.queryForObject("SELECT consumed_amount FROM shift_budget_allocations WHERE id = ?",
                BigDecimal.class, allocation);
    }

    private long deferredRows() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM shift_budget_record_deferrals WHERE shift_id = ?",
                Long.class, scheduleId);
    }
}
