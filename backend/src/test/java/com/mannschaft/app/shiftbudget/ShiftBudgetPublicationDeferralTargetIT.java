package com.mannschaft.app.shiftbudget;

import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetClosePeriodEntity;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetMonthlyCloseEventEntity;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetClosePeriodRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetMonthlyCloseEventRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetRecordDeferralRepository;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationDeferralTargetStore;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.Completion;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.ExecutionKey;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static com.mannschaft.app.shiftbudget.ShiftBudgetPublicationGenerationTestFixture.SLOT_DATE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ShiftBudgetPublicationDeferralTargetIT extends AbstractMySqlIntegrationTest {
    private static final long ACTOR = 9461L;
    private static final long GENERATION = 5L;
    private static final String FIRST_OWNER = "first-owner";
    private static final String NEXT_OWNER = "next-owner";

    @Autowired private ShiftBudgetPublicationDeferralTargetStore targets;
    @Autowired private ShiftBudgetPublicationOperationJournal journal;
    @Autowired private ShiftBudgetRecordDeferralRepository deferrals;
    @Autowired private ShiftBudgetAllocationRepository allocations;
    @Autowired private ShiftBudgetClosePeriodRepository periods;
    @Autowired private ShiftBudgetMonthlyCloseEventRepository events;
    @Autowired private ShiftScheduleRepository schedules;
    @Autowired private TransactionTemplate tx;
    @Autowired private JdbcTemplate jdbc;
    @PersistenceContext private EntityManager em;

    private final UUID deferral = UUID.randomUUID();
    private Long organization;
    private Long team;
    private Long schedule;
    private Long allocation;
    private UUID closePeriod;
    private UUID closeEvent;

    @BeforeEach
    void setUp() {
        String slug = "replay-" + UUID.randomUUID().toString().substring(0, 18);
        tx.executeWithoutResult(status -> {
            organization = TeamOrgFixtureHelper.insertOrganization(em, "公開回収組織", slug);
            team = TeamOrgFixtureHelper.insertTeam(em, "公開回収チーム", slug);
            schedule = schedules.save(ShiftBudgetPublicationGenerationTestFixture.schedule(team, ACTOR)).getId();
            allocation = allocations.save(ShiftBudgetPublicationGenerationTestFixture.allocation(organization, team, ACTOR))
                    .getId();
            closePeriod = periods.save(ShiftBudgetClosePeriodEntity.builder().organizationId(organization)
                    .periodKey("2026-07").periodStart(SLOT_DATE).periodEnd(SLOT_DATE.plusDays(30)).closingDay(31)
                    .build()).getId();
            closeEvent = events.save(ShiftBudgetMonthlyCloseEventEntity.builder().allocationId(allocation)
                    .targetMonth("2026-07").closePeriodId(closePeriod).journalDate(SLOT_DATE)
                    .state(ShiftBudgetCloseEventState.PREPARED).origin(ShiftBudgetCloseEventOrigin.CLOSE)
                    .actorKind(ShiftBudgetCloseActorKind.BATCH).lineCount(0).plannedTotal(BigDecimal.ZERO)
                    .preparedAt(Instant.parse("2026-07-01T01:00:00Z")).build()).getId();
        });
        assertThat(deferrals.insertPendingIgnore(UuidBytes.toBytes(deferral), schedule, UuidBytes.toBytes(closeEvent)))
                .isOne();
    }

    @AfterEach
    void cleanUp() {
        if (closeEvent == null) {
            return;
        }
        jdbc.update("DELETE FROM shift_budget_publication_deferral_targets WHERE deferral_id = UUID_TO_BIN(?)",
                deferral.toString());
        jdbc.update("DELETE FROM shift_budget_publication_executions WHERE shift_schedule_id = ?", schedule);
        jdbc.update("DELETE FROM shift_budget_record_deferrals WHERE id = UUID_TO_BIN(?)", deferral.toString());
        jdbc.update("DELETE FROM shift_budget_monthly_close_events WHERE id = UUID_TO_BIN(?)", closeEvent.toString());
        jdbc.update("DELETE FROM shift_budget_close_periods WHERE id = UUID_TO_BIN(?)", closePeriod.toString());
        jdbc.update("DELETE FROM shift_budget_allocations WHERE id = ?", allocation);
        jdbc.update("DELETE FROM shift_schedules WHERE id = ?", schedule);
        jdbc.update("DELETE FROM teams WHERE id = ?", team);
        jdbc.update("DELETE FROM organizations WHERE id = ?", organization);
    }

    @Test
    @DisplayName("実在する遅延記録の有効な所有者だけが対象を保存・取得できる")
    void requiresCurrentPendingLeaseAndPreservesBindingAcrossOwners() {
        assertThat(targets.bindOrRenew(UUID.randomUUID(), FIRST_OWNER, schedule, GENERATION)).isEmpty();
        assertThat(bind(FIRST_OWNER, GENERATION)).isEmpty();
        claim(FIRST_OWNER);
        assertThat(bind(NEXT_OWNER, GENERATION)).isEmpty();
        assertThatThrownBy(() -> targets.bindOrRenew(deferral, FIRST_OWNER, schedule + 1, GENERATION))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(bindingCount()).isZero();

        jdbc.update("UPDATE shift_budget_record_deferrals SET lease_until = NOW(6) + INTERVAL 10 SECOND"
                + " WHERE id = UUID_TO_BIN(?)", deferral.toString());
        ExecutionKey chosen = bind(FIRST_OWNER, GENERATION).orElseThrow();
        assertThat(jdbc.queryForObject("""
                SELECT TIMESTAMPDIFF(SECOND, NOW(6), lease_until) FROM shift_budget_record_deferrals
                WHERE id = UUID_TO_BIN(?)
                """, Long.class, deferral.toString())).isGreaterThan(1500L);
        assertThat(chosen.scheduleId()).isEqualTo(schedule);
        assertThat(chosen.generation()).isEqualTo(GENERATION);
        assertThat(bind(FIRST_OWNER, GENERATION)).contains(chosen);
        assertThat(bind(FIRST_OWNER, GENERATION + 1)).contains(chosen);

        jdbc.update("UPDATE shift_budget_record_deferrals SET lease_until = NOW(6) - INTERVAL 1 SECOND"
                + " WHERE id = UUID_TO_BIN(?)", deferral.toString());
        assertThat(bind(FIRST_OWNER, GENERATION)).isEmpty();
        claim(NEXT_OWNER);
        assertThat(bind(FIRST_OWNER, GENERATION)).isEmpty();
        assertThat(bind(NEXT_OWNER, GENERATION)).contains(chosen);
        assertThat(bindingCount()).isOne();

        assertThat(deferrals.resolve(UuidBytes.toBytes(deferral), NEXT_OWNER, "REPLAYED")).isOne();
        assertThat(bind(NEXT_OWNER, GENERATION)).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(value = Completion.class, names = {"SUCCEEDED", "HANDED_OFF"})
    @DisplayName("正常に処理済みの実行は新しい世代でも置き換えない")
    void neverReplacesSuccessfulOrHandedOffBinding(Completion completion) {
        claim(FIRST_OWNER);
        ExecutionKey existing = bind(FIRST_OWNER, GENERATION).orElseThrow();
        assertThat(journal.tryFinishExecution(existing, completion)).isTrue();
        assertThat(bind(FIRST_OWNER, GENERATION + 1)).contains(existing);
        assertThat(journal.findExecutionCompletion(existing)).contains(completion);
    }

    @Test
    @DisplayName("失効済み実行行が別TXでロック中でも、公開世代を前進させて同じ新実行を再開できる")
    void advancesOnlyPastExactStaleWithoutLockingExecution() {
        claim(FIRST_OWNER);
        ExecutionKey first = bind(FIRST_OWNER, GENERATION).orElseThrow();
        assertThat(journal.tryFinishExecution(first, Completion.STALE)).isTrue();
        assertThat(bind(FIRST_OWNER, GENERATION - 1)).contains(first);
        assertThat(bind(FIRST_OWNER, GENERATION)).contains(first);

        try (var executor = Executors.newSingleThreadExecutor()) {
            ExecutionKey newer = tx.execute(status -> {
                jdbc.queryForObject("""
                        SELECT terminal_outcome FROM shift_budget_publication_executions
                        WHERE execution_id = UUID_TO_BIN(?) FOR UPDATE
                        """, String.class, first.executionId().toString());
                try {
                    return executor.submit(() -> bind(FIRST_OWNER, GENERATION + 1).orElseThrow())
                            .get(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                } catch (ExecutionException | TimeoutException e) {
                    throw new AssertionError(e);
                }
            });
            assertThat(newer.generation()).isEqualTo(GENERATION + 1);
            assertThat(newer.executionId()).isNotEqualTo(first.executionId());
            assertThat(bind(FIRST_OWNER, GENERATION + 1)).contains(newer);
            assertThat(bind(FIRST_OWNER, GENERATION + 2)).contains(newer);
        }
        assertThat(journal.findExecutionCompletion(first)).contains(Completion.STALE);
        assertThat(bindingCount()).isOne();
    }

    private Optional<ExecutionKey> bind(String owner, long generation) {
        return targets.bindOrRenew(deferral, owner, schedule, generation);
    }

    private void claim(String owner) {
        assertThat(deferrals.claim(UuidBytes.toBytes(deferral), owner)).isOne();
    }

    private long bindingCount() {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM shift_budget_publication_deferral_targets WHERE deferral_id = UUID_TO_BIN(?)
                """, Long.class, deferral.toString());
    }
}
