package com.mannschaft.app.shift;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.shift.api.ShiftPublicationReservationApi;
import com.mannschaft.app.shift.service.ShiftAutoArchiveBatchService;
import com.mannschaft.app.shift.service.ShiftManageAccessGate;
import com.mannschaft.app.shift.service.ShiftScheduleFacade;
import com.mannschaft.app.shift.service.ShiftScheduleService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.mannschaft.app.shift.api.ShiftPublicationReservationApi.Outcome.COMMITTED;
import static com.mannschaft.app.shift.api.ShiftPublicationReservationApi.ReservationState.ACTIVE;
import static com.mannschaft.app.shift.api.ShiftPublicationReservationApi.ReservationState.UNAVAILABLE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.mock;

/** 予約保有中の公開状態変更を実MySQLで検証する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ShiftPublicationReservedMutationIT extends AbstractMySqlIntegrationTest {
    private static final long GENERATION = 3;
    private static final long ACTOR = 94L;

    @Autowired private ShiftPublicationReservationApi reservations;
    @Autowired private ShiftScheduleService scheduleService;
    @Autowired private ShiftAutoArchiveBatchService autoArchive;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private DataSource dataSource;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private ScopeLifecycleLockService lifecycleLockService;
    @Autowired private TeamWaiverScopeLifecycleQuery teamLifecycleQuery;
    @PersistenceContext private EntityManager em;

    private TeamOrgFixtureHelper.CommittedTeam committedTeam;

    private final List<Long> schedules = new ArrayList<>();
    private final List<UUID> attempts = new ArrayList<>();

    @BeforeEach
    void applyReservationMigration() {
        committedTeam = TeamOrgFixtureHelper.commitTeam(transactionManager, em, "4308 予約試練チーム");
        // 共通MySQL基底はFlyway無効のため、予約表だけ製品DDLを適用する。
        Integer exists = jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema = DATABASE() AND table_name = 'shift_publication_reservations'
                """, Integer.class);
        if (exists != null && exists == 0) {
            new ResourceDatabasePopulator(new ClassPathResource(
                    "db/migration/V290.20261208044200__create_shift_publication_reservations.sql"))
                    .execute(dataSource);
        }
    }

    @AfterEach
    void cleanup() {
        for (UUID attempt : attempts) {
            jdbc.update("DELETE FROM shift_publication_reservations WHERE id = UUID_TO_BIN(?)", attempt.toString());
        }
        for (Long schedule : schedules) {
            jdbc.update("DELETE FROM shift_schedules WHERE id = ?", schedule);
        }
        if (committedTeam != null) {
            committedTeam.rollbackAndDelete(transactionManager, em);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"ARCHIVED", "ADJUSTING", "DELETE"})
    void activeReservationProtectsPublishedStateUntilTerminalOutcome(String change) {
        long schedule = createSchedule("PUBLISHED", false);
        UUID attempt = createAttempt();
        assertThat(reservations.reserve(schedule, GENERATION, attempt)).isEqualTo(ACTIVE);

        assertConflict(catchThrowable(() -> change(schedule, change)));
        assertState(schedule, "PUBLISHED", false);

        reservations.close(schedule, GENERATION, attempt, COMMITTED);
        change(schedule, change);
        assertState(schedule, change.equals("DELETE") ? "PUBLISHED" : change, change.equals("DELETE"));
        assertThat(reservations.reserve(schedule, GENERATION, createAttempt())).isEqualTo(UNAVAILABLE);
    }

    @Test
    void publicGenerationCanAdvanceAfterTerminalOutcomeButNotDuringAnActiveReservation() {
        long schedule = createSchedule("PUBLISHED", false);
        UUID attempt = createAttempt();
        assertThat(reservations.reserve(schedule, GENERATION, attempt)).isEqualTo(ACTIVE);
        // 新旧版の混在に対する防御。通常の公開取消は予約がある間、この状態を作れない。
        jdbc.update("UPDATE shift_schedules SET status = 'ADJUSTING' WHERE id = ?", schedule);
        assertConflict(catchThrowable(() -> change(schedule, "PUBLISHED")));
        assertState(schedule, "ADJUSTING", false);

        reservations.close(schedule, GENERATION, attempt, COMMITTED);
        change(schedule, "PUBLISHED");
        assertState(schedule, "PUBLISHED", false);
        assertThat(jdbc.queryForObject("SELECT publication_generation FROM shift_schedules WHERE id = ?",
                Long.class, schedule)).isEqualTo(GENERATION + 1);
        assertThat(reservations.reserve(schedule, GENERATION, createAttempt())).isEqualTo(UNAVAILABLE);
    }

    @Test
    void unarchiveHonorsReservationAndAdvancesGenerationOnlyOnceAfterTerminalOutcome() {
        long schedule = createSchedule("PUBLISHED", false);
        UUID attempt = createAttempt();
        assertThat(reservations.reserve(schedule, GENERATION, attempt)).isEqualTo(ACTIVE);
        // 通常のアーカイブでは作れない旧版混在相当の状態で、解除経路自身の予約照合を検証する。
        jdbc.update("UPDATE shift_schedules SET status = 'ARCHIVED' WHERE id = ?", schedule);

        assertConflict(catchThrowable(() -> change(schedule, "UNARCHIVE")));
        assertState(schedule, "ARCHIVED", false);
        assertThat(jdbc.queryForObject("SELECT publication_generation FROM shift_schedules WHERE id = ?",
                Long.class, schedule)).isEqualTo(GENERATION);

        reservations.close(schedule, GENERATION, attempt, COMMITTED);
        change(schedule, "UNARCHIVE");
        assertState(schedule, "PUBLISHED", false);
        assertThat(jdbc.queryForObject("SELECT publication_generation FROM shift_schedules WHERE id = ?",
                Long.class, schedule)).isEqualTo(GENERATION + 1);
        assertThat(reservations.reserve(schedule, GENERATION, createAttempt())).isEqualTo(UNAVAILABLE);
        assertThat(reservations.reserve(schedule, GENERATION + 1, createAttempt())).isEqualTo(ACTIVE);
    }

    @Test
    void autoArchiveDefersReservedParentButArchivesLaterCandidateAndPicksDeferredParentUp() {
        long held = createSchedule("PUBLISHED", true);
        long next = createSchedule("PUBLISHED", true);
        UUID attempt = createAttempt();
        assertThat(reservations.reserve(held, GENERATION, attempt)).isEqualTo(ACTIVE);

        runArchiveIgnoringSchedulerLock();
        assertState(held, "PUBLISHED", false);
        assertState(next, "ARCHIVED", false);

        reservations.close(held, GENERATION, attempt, COMMITTED);
        runArchiveIgnoringSchedulerLock();
        assertState(held, "ARCHIVED", false);
    }

    @Test
    void parentLockContentionReturnsConflictBeforeTheLockHolderFinishes() {
        long schedule = createSchedule("PUBLISHED", false);
        var tx = new TransactionTemplate(transactionManager);
        try (var worker = Executors.newSingleThreadExecutor()) {
            tx.executeWithoutResult(status -> {
                jdbc.queryForObject("SELECT id FROM shift_schedules WHERE id = ? FOR UPDATE",
                        Long.class, schedule);
                var change = worker.submit(() -> catchThrowable(() -> change(schedule, "ARCHIVED")));
                try {
                    // 保持中のTXの外から操作し、親ロック解放前にエラーが確定したことを観測する。
                    assertConflict(change.get(4, TimeUnit.SECONDS));
                } catch (Exception e) {
                    change.cancel(true);
                    throw new AssertionError("親行を待ち続けずに 409 を返すこと", e);
                }
            });
        }
        assertState(schedule, "PUBLISHED", false);
        change(schedule, "ARCHIVED");
        assertState(schedule, "ARCHIVED", false);
    }

    @Test
    void autoArchivePassesAnImmediatelyLockedCandidateWithoutDelayingLaterCandidates() {
        long held = createSchedule("PUBLISHED", true);
        long next = createSchedule("PUBLISHED", true);
        var tx = new TransactionTemplate(transactionManager);
        try (var worker = Executors.newSingleThreadExecutor()) {
            tx.executeWithoutResult(status -> {
                jdbc.queryForObject("SELECT id FROM shift_schedules WHERE id = ? FOR UPDATE",
                        Long.class, held);
                var job = worker.submit(this::runArchiveIgnoringSchedulerLock);
                try {
                    job.get(4, TimeUnit.SECONDS);
                } catch (Exception e) {
                    job.cancel(true);
                    throw new AssertionError("先頭の親ロックが解放される前に後続を処理すること", e);
                }
                assertState(held, "PUBLISHED", false);
                assertState(next, "ARCHIVED", false);
            });
        }
        runArchiveIgnoringSchedulerLock();
        assertState(held, "ARCHIVED", false);
    }

    private void runArchiveIgnoringSchedulerLock() {
        // ShedLockだけを外し、旧実装の @Transactional でも意味のあるREDになるよう外側のTXを再現する。
        ShiftAutoArchiveBatchService target = AopTestUtils.getUltimateTargetObject(autoArchive);
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> target.runArchive());
    }

    private void change(long schedule, String change) {
        // 認可自体は既存スコープ契約試験の責務。ここは認可後の実TXと競合応答に絞る。
        var facade = new ShiftScheduleFacade(scheduleService, null, mock(ShiftManageAccessGate.class),
                null, lifecycleLockService, teamLifecycleQuery, null, null);
        if (change.equals("DELETE")) {
            facade.deleteSchedule(schedule, ACTOR);
        } else if (change.equals("UNARCHIVE")) {
            facade.unarchiveSchedule(schedule, ACTOR);
        } else {
            facade.transitionStatus(schedule, change, ACTOR);
        }
    }

    private void assertState(long schedule, String expectedStatus, boolean deleted) {
        assertThat(jdbc.queryForObject("SELECT status FROM shift_schedules WHERE id = ?", String.class, schedule))
                .isEqualTo(expectedStatus);
        assertThat(jdbc.queryForObject("SELECT deleted_at IS NOT NULL FROM shift_schedules WHERE id = ?",
                Boolean.class, schedule)).isEqualTo(deleted);
    }

    private void assertConflict(Throwable error) {
        assertThat(error).isInstanceOfSatisfying(BusinessException.class,
                failure -> assertThat(failure.getErrorCode()).isEqualTo(ShiftErrorCode.OPTIMISTIC_LOCK_CONFLICT));
    }

    private UUID createAttempt() {
        UUID id = UUID.randomUUID();
        attempts.add(id);
        return id;
    }

    private long createSchedule(String status, boolean expired) {
        Long id = jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Long>) connection -> {
            try (var statement = connection.prepareStatement("""
                    INSERT INTO shift_schedules
                        (team_id, title, period_type, start_date, end_date, status, published_at, publication_generation,
                         version, is_reminder_sent, is_reminder_sent_48h, is_low_submission_alerted, created_at, updated_at)
                    VALUES (?, '4308 予約試練', 'WEEKLY', DATE_SUB(CURRENT_DATE, INTERVAL 35 DAY), ?, ?, UTC_TIMESTAMP(), ?,
                            0, FALSE, FALSE, FALSE, UTC_TIMESTAMP(), UTC_TIMESTAMP())
                    """, java.sql.Statement.RETURN_GENERATED_KEYS)) {
                statement.setLong(1, committedTeam.id());
                statement.setObject(2, expired ? LocalDate.now(ShiftArchivePolicy.ZONE).minusDays(28) : LocalDate.now(ShiftArchivePolicy.ZONE).plusDays(7));
                statement.setString(3, status);
                statement.setLong(4, GENERATION);
                statement.executeUpdate();
                try (var keys = statement.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("試練データの採番失敗");
                    }
                    return keys.getLong(1);
                }
            }
        });
        assertThat(id).isNotNull();
        schedules.add(id);
        return id;
    }
}
