package com.mannschaft.app.shift;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.shift.api.ShiftPublicationReservationApi;
import com.mannschaft.app.shift.api.ShiftPublicationReservationApi.Outcome;
import com.mannschaft.app.shift.api.ShiftPublicationReservationApi.ReservedSlotInput;
import com.mannschaft.app.shift.dto.SlotAssignmentMoveRequest;
import com.mannschaft.app.shift.dto.SlotAssignmentPatchRequest;
import com.mannschaft.app.shift.dto.UpdateShiftSlotRequest;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shift.service.ShiftOverlapAssignmentPurgeWorker;
import com.mannschaft.app.shift.service.ShiftPublicationReservationService;
import com.mannschaft.app.shift.service.ShiftSlotService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.LockDataPageResidency;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static com.mannschaft.app.shift.api.ShiftPublicationReservationApi.Outcome.ABORTED;
import static com.mannschaft.app.shift.api.ShiftPublicationReservationApi.Outcome.COMMITTED;
import static com.mannschaft.app.shift.api.ShiftPublicationReservationApi.ReservationState.ACTIVE;
import static com.mannschaft.app.shift.api.ShiftPublicationReservationApi.ReservationState.BUSY;
import static com.mannschaft.app.shift.api.ShiftPublicationReservationApi.ReservationState.UNAVAILABLE;
import static com.mannschaft.app.shift.ShiftErrorCode.OPTIMISTIC_LOCK_CONFLICT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** シフト親ロックと同じ行で直列化する公開予約を実MySQLで検証する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ShiftPublicationReservationIT extends AbstractMySqlIntegrationTest {
    private static final long GENERATION = 3;
    private static final long MISSING_SCHEDULE_ID = Long.MAX_VALUE;
    private static final LocalDate SLOT_DATE = LocalDate.of(2026, 12, 9);
    private static final long ASSIGNEE = 4308L;

    @Autowired private ShiftPublicationReservationApi reservations;
    @Autowired private ShiftPublicationReservationService reservationService;
    @Autowired private ShiftScheduleRepository scheduleRepository;
    @Autowired private ShiftSlotRepository slotRepository;
    @Autowired private ShiftSlotService slotService;
    @Autowired private ShiftOverlapAssignmentPurgeWorker overlapWorker;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private DataSource dataSource;
    @Autowired private PlatformTransactionManager transactionManager;

    private final List<Long> schedules = new ArrayList<>();
    private final List<Long> slots = new ArrayList<>();
    private Long ownedTeamId;
    private String ownedTeamSlug;
    private final List<UUID> attempts = new ArrayList<>();

    @BeforeEach
    void applyReservationMigration() {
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
        for (Long slot : slots) {
            jdbc.update("DELETE FROM shift_overlap_assignment_purges WHERE slot_id = ?", slot);
            jdbc.update("DELETE FROM shift_assignments WHERE slot_id = ?", slot);
        }
        for (Long slot : slots) {
            jdbc.update("DELETE FROM shift_slots WHERE id = ?", slot);
        }
        for (Long schedule : schedules) {
            jdbc.update("DELETE FROM shift_schedules WHERE id = ?", schedule);
        }
        if (ownedTeamId != null) {
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM teams WHERE id = ? AND slug = ?",
                    Long.class, ownedTeamId, ownedTeamSlug)).isEqualTo(1L);
            jdbc.update("DELETE FROM scope_lifecycle_locks WHERE scope_kind = 'TEAM' AND scope_id = ?", ownedTeamId);
            jdbc.update("DELETE FROM teams WHERE id = ? AND slug = ?", ownedTeamId, ownedTeamSlug);
        }
    }

    @Test
    void livePublishedGenerationIsReservedAndTerminalReplayDoesNotReopen() {
        long schedule = createSchedule("PUBLISHED");
        UUID attempt = createAttempt();
        assertThat(reservations.reserve(schedule, GENERATION, attempt)).isEqualTo(ACTIVE);
        assertThat(reservations.reserve(schedule, GENERATION, attempt)).isEqualTo(ACTIVE);
        assertThat(reservations.reserve(schedule, GENERATION, createAttempt())).isEqualTo(BUSY);
        assertThat(reservations.close(schedule, GENERATION, attempt, COMMITTED)).isEqualTo(ShiftPublicationReservationApi.ReservationState.COMMITTED);
        assertThat(reservations.close(schedule, GENERATION, attempt, COMMITTED)).isEqualTo(ShiftPublicationReservationApi.ReservationState.COMMITTED);
        assertThat(reservations.reserve(schedule, GENERATION, attempt)).isEqualTo(ShiftPublicationReservationApi.ReservationState.COMMITTED);
        assertThatThrownBy(() -> reservations.close(schedule, GENERATION, attempt, ABORTED))
                .isInstanceOf(IllegalStateException.class);

        assertThat(reservations.reserve(schedule, GENERATION, createAttempt())).isEqualTo(ACTIVE);
    }

    @Test
    void reservedSlotReadUsesCommittedInputEvenWhenCallerAlreadyReadTheOldSlot() {
        long schedule = createSchedule("PUBLISHED");
        long slotId = createSlot(schedule, 9, 12, List.of(ASSIGNEE)).getId();
        UUID attempt = createAttempt();
        var writer = new TransactionTemplate(transactionManager);
        writer.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            assertThat(slotRepository.findById(slotId).orElseThrow().getStartTime())
                    .isEqualTo(LocalTime.of(9, 0));
            writer.executeWithoutResult(writeStatus -> {
                scheduleRepository.findByIdForUpdate(schedule).orElseThrow();
                slotRepository.findByIdForUpdate(slotId).orElseThrow().applyUpdate(
                        SLOT_DATE.plusDays(1), LocalTime.of(22, 0), LocalTime.of(3, 0),
                        null, null, ShiftAssignedUserIds.serialize(List.of(ASSIGNEE + 1)), null, true);
            });

            assertThat(reservations.reserve(schedule, GENERATION, attempt)).isEqualTo(ACTIVE);
            var input = reservations.readReservedSlot(schedule, GENERATION, attempt, slotId).orElseThrow();
            assertThat(input).isEqualTo(new ReservedSlotInput(
                    slotId, SLOT_DATE.plusDays(1), LocalTime.of(22, 0), LocalTime.of(3, 0), true,
                    List.of(ASSIGNEE + 1)));
            assertThatThrownBy(() -> input.assignedUserIds().add(ASSIGNEE))
                    .isInstanceOf(UnsupportedOperationException.class);
        });
    }

    @Test
    void reservedSlotReadRejectsWrongReservationAndIgnoresSlotsOutsideTheParent() {
        long schedule = createSchedule("PUBLISHED");
        long otherSchedule = createSchedule("PUBLISHED");
        long slotId = createSlot(schedule, 9, 12, List.of()).getId();
        long otherSlotId = createSlot(otherSchedule, 9, 12, List.of(ASSIGNEE)).getId();
        long deletedSlotId = createSlot(schedule, 14, 17, List.of(ASSIGNEE)).getId();
        UUID attempt = createAttempt();
        UUID unreserved = createAttempt();
        new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                assertThat(slotRepository.softDeleteById(deletedSlotId)).isEqualTo(1));
        assertThat(reservations.reserve(schedule, GENERATION, attempt)).isEqualTo(ACTIVE);

        assertThat(reservations.readReservedSlot(schedule, GENERATION, attempt, slotId).orElseThrow()
                .assignedUserIds()).isEmpty();
        assertThat(reservations.readReservedSlot(schedule, GENERATION, attempt, otherSlotId)).isEmpty();
        assertThat(reservations.readReservedSlot(schedule, GENERATION, attempt, deletedSlotId)).isEmpty();
        assertThatThrownBy(() -> reservations.readReservedSlot(schedule, GENERATION, unreserved, slotId))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> reservations.readReservedSlot(otherSchedule, GENERATION, attempt, otherSlotId))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> reservations.readReservedSlot(schedule, GENERATION + 1, attempt, slotId))
                .isInstanceOf(IllegalStateException.class);
    }

    @ParameterizedTest
    @EnumSource(Outcome.class)
    void reservedSlotReadRejectsClosedReservation(Outcome outcome) {
        long schedule = createSchedule("PUBLISHED");
        long slotId = createSlot(schedule, 9, 12, List.of(ASSIGNEE)).getId();
        UUID attempt = createAttempt();
        assertThat(reservations.reserve(schedule, GENERATION, attempt)).isEqualTo(ACTIVE);
        assertThat(reservations.close(schedule, GENERATION, attempt, outcome))
                .isEqualTo(ShiftPublicationReservationApi.ReservationState.valueOf(outcome.name()));

        assertThatThrownBy(() -> reservations.readReservedSlot(schedule, GENERATION, attempt, slotId))
                .isInstanceOf(IllegalStateException.class);
    }

    @ParameterizedTest
    @EnumSource(Outcome.class)
    void reservationAndTerminalTimesAreUtcAndReplaysKeepBothTimes(Outcome outcome) {
        long schedule = createSchedule("PUBLISHED");
        UUID attempt = createAttempt();
        UUID otherAttempt = createAttempt();

        inNonUtcSession(service -> {
            Instant beforeReserve = utcNow();
            assertThat(service.reserve(schedule, GENERATION, attempt)).isEqualTo(ACTIVE);
            var reserved = reservationTimes(attempt);
            assertThat(reserved.createdAt()).isBetween(beforeReserve, utcNow());
            assertThat(reserved.updatedAt()).isEqualTo(reserved.createdAt());

            assertThat(service.reserve(schedule, GENERATION, attempt)).isEqualTo(ACTIVE);
            assertThat(service.reserve(schedule, GENERATION, otherAttempt)).isEqualTo(BUSY);
            assertThat(reservationTimes(attempt)).isEqualTo(reserved);

            Instant beforeClose = utcNow();
            var terminal = ShiftPublicationReservationApi.ReservationState.valueOf(outcome.name());
            assertThat(service.close(schedule, GENERATION, attempt, outcome)).isEqualTo(terminal);
            var closed = reservationTimes(attempt);
            assertThat(closed.createdAt()).isEqualTo(reserved.createdAt());
            assertThat(closed.updatedAt()).isBetween(beforeClose, utcNow()).isAfter(reserved.updatedAt());

            assertThat(service.close(schedule, GENERATION, attempt, outcome)).isEqualTo(terminal);
            assertThat(service.reserve(schedule, GENERATION, attempt)).isEqualTo(terminal);
            assertThat(reservationTimes(attempt)).isEqualTo(closed);
        });
    }

    @Test
    void abortBeforeReservationCreatesUtcTimesAndKeepsThemOnReplay() {
        UUID attempt = createAttempt();
        inNonUtcSession(service -> {
            Instant beforeAbort = utcNow();
            assertThat(service.close(MISSING_SCHEDULE_ID, GENERATION, attempt, ABORTED))
                    .isEqualTo(ShiftPublicationReservationApi.ReservationState.ABORTED);
            var aborted = reservationTimes(attempt);
            assertThat(aborted.createdAt()).isBetween(beforeAbort, utcNow());
            assertThat(aborted.updatedAt()).isEqualTo(aborted.createdAt());

            assertThat(service.close(MISSING_SCHEDULE_ID, GENERATION, attempt, ABORTED))
                    .isEqualTo(ShiftPublicationReservationApi.ReservationState.ABORTED);
            assertThat(reservationTimes(attempt)).isEqualTo(aborted);
        });
    }

    @Test
    void stalePrivateDeletedAndMissingParentsDoNotCreateReservation() {
        long published = createSchedule("PUBLISHED");
        long draft = createSchedule("DRAFT");
        long deleted = createSchedule("PUBLISHED");
        jdbc.update("UPDATE shift_schedules SET deleted_at = UTC_TIMESTAMP() WHERE id = ?", deleted);

        assertUnavailable(published, GENERATION - 1);
        assertUnavailable(draft, GENERATION);
        assertUnavailable(deleted, GENERATION);
        assertUnavailable(MISSING_SCHEDULE_ID, GENERATION);
    }

    @Test
    void abortCanArriveFirstWithoutAParentAndDoesNotReleaseAnotherAttempt() {
        UUID missing = createAttempt();
        assertThat(reservations.close(MISSING_SCHEDULE_ID, GENERATION, missing, ABORTED))
                .isEqualTo(ShiftPublicationReservationApi.ReservationState.ABORTED);
        assertThat(reservations.reserve(MISSING_SCHEDULE_ID, GENERATION, missing)).isEqualTo(ShiftPublicationReservationApi.ReservationState.ABORTED);

        long schedule = createSchedule("PUBLISHED");
        UUID held = createAttempt();
        UUID delayed = createAttempt();
        assertThat(reservations.reserve(schedule, GENERATION, held)).isEqualTo(ACTIVE);
        assertThatThrownBy(() -> reservations.close(schedule, GENERATION, delayed, COMMITTED))
                .isInstanceOf(IllegalStateException.class);
        assertThat(reservations.close(schedule, GENERATION, delayed, ABORTED)).isEqualTo(ShiftPublicationReservationApi.ReservationState.ABORTED);
        assertThat(reservations.reserve(schedule, GENERATION, delayed)).isEqualTo(ShiftPublicationReservationApi.ReservationState.ABORTED);
        assertThat(reservations.reserve(schedule, GENERATION, held)).isEqualTo(ACTIVE);
    }

    @Test
    void sameAttemptCannotBeReusedForAnotherParentOrGeneration() {
        long first = createSchedule("PUBLISHED");
        long second = createSchedule("PUBLISHED");
        UUID attempt = createAttempt();
        assertThat(reservations.reserve(first, GENERATION, attempt)).isEqualTo(ACTIVE);

        assertThatThrownBy(() -> reservations.reserve(second, GENERATION, attempt))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> reservations.close(first, GENERATION + 1, attempt, ABORTED))
                .isInstanceOf(IllegalStateException.class);
        assertThat(reservations.reserve(first, GENERATION, attempt)).isEqualTo(ACTIVE);
    }

    @Test
    void competingAttemptsCreateOneActiveReservation() throws Exception {
        long schedule = createSchedule("PUBLISHED");
        List<UUID> contenders = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            contenders.add(createAttempt());
        }

        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(contenders.size())) {
            var futures = contenders.stream().map(attempt -> pool.submit(() -> {
                assertThat(start.await(30, TimeUnit.SECONDS)).isTrue();
                return reservations.reserve(schedule, GENERATION, attempt);
            })).toList();
            start.countDown();

            var states = new ArrayList<ShiftPublicationReservationApi.ReservationState>();
            for (var future : futures) {
                states.add(future.get(30, TimeUnit.SECONDS));
            }
            assertThat(states).containsOnly(ACTIVE, BUSY).containsOnlyOnce(ACTIVE);
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM shift_publication_reservations WHERE active_shift_schedule_id = ?
                    """, Integer.class, schedule)).isEqualTo(1);
        }
    }

    @Test
    void publicationChangeHoldingParentLockWinsBeforeReservation() throws Exception {
        long schedule = createSchedule("PUBLISHED");
        UUID attempt = createAttempt();
        var transaction = new TransactionTemplate(transactionManager);
        try (var pool = Executors.newSingleThreadExecutor()) {
            Future<ShiftPublicationReservationApi.ReservationState> result = transaction.execute(status -> {
                jdbc.update("UPDATE shift_schedules SET status = 'ARCHIVED' WHERE id = ?", schedule);
                var pending = pool.submit(() -> reservations.reserve(schedule, GENERATION, attempt));
                // LOCK_DATA はページがバッファプールに無いと NULL になり、続いている待機を数えられない
                // （CMP-261212-0237）。観測の直前に親行を読み（保持側の TX 内の一貫性読み取り）、ページを載せ直す。
                await().atMost(Duration.ofSeconds(15)).until(() -> {
                    LockDataPageResidency.touch(jdbc, "shift_schedules", schedule);
                    return jdbc.queryForObject("""
                        SELECT COUNT(*)
                        FROM performance_schema.data_lock_waits w
                        JOIN performance_schema.data_locks l ON l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID
                        WHERE l.OBJECT_SCHEMA = DATABASE() AND l.OBJECT_NAME = 'shift_schedules'
                          AND l.INDEX_NAME = 'PRIMARY' AND l.LOCK_DATA = ?
                        """, Integer.class, String.valueOf(schedule)) > 0;
                });
                return pending;
            });
            assertThat(result).isNotNull();
            assertThat(result.get(30, TimeUnit.SECONDS)).isEqualTo(UNAVAILABLE);
        }
    }

    @Test
    void parentLockHolderSeesReservationEvenWithAnEarlierMySqlSnapshot() {
        long schedule = createSchedule("PUBLISHED");
        UUID attempt = createAttempt();
        var transaction = new TransactionTemplate(transactionManager);

        transaction.executeWithoutResult(status -> {
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM shift_publication_reservations WHERE active_shift_schedule_id = ?
                    """, Integer.class, schedule)).isZero();
            assertThat(reservations.reserve(schedule, GENERATION, attempt)).isEqualTo(ACTIVE);
            assertThat(scheduleRepository.findByIdForUpdate(schedule)).isPresent();
            assertThat(reservationService.hasActiveReservation(schedule)).isTrue();
        });

        reservations.close(schedule, GENERATION, attempt, COMMITTED);
        transaction.executeWithoutResult(status -> {
            assertThat(scheduleRepository.findByIdForUpdate(schedule)).isPresent();
            assertThat(reservationService.hasActiveReservation(schedule)).isFalse();
        });
    }

    @Test
    void activeReservationBlocksChangesToSlotInputsAndAllowsAnUnrelatedNote() {
        long schedule = createSchedule("PUBLISHED");
        var source = createSlot(schedule, 9, 12, List.of(ASSIGNEE));
        var target = createSlot(schedule, 13, 16, List.of());
        UUID attempt = createAttempt();
        assertThat(reservations.reserve(schedule, GENERATION, attempt)).isEqualTo(ACTIVE);

        var dateChange = new UpdateShiftSlotRequest(SLOT_DATE.plusDays(1), null, null, null, null, null, null);
        var timeChange = new UpdateShiftSlotRequest(null, LocalTime.of(10, 0), null, null, null, null, null);
        var assignmentChange = new UpdateShiftSlotRequest(null, null, null, null, null, List.of(), null);
        for (UpdateShiftSlotRequest update : List.of(dateChange, timeChange, assignmentChange)) {
            assertReservationConflict(() -> slotService.updateSlot(source.getId(), update, ASSIGNEE, ignored -> { }, slotService.resolveSlotTeamId(source.getId()), 0L));
        }
        assertReservationConflict(() -> slotService.patchSlotAssignments(source.getId(),
                new SlotAssignmentPatchRequest(null, List.of(ASSIGNEE), source.getVersion()), ASSIGNEE, slotService.resolveSlotTeamId(source.getId()), 0L));
        assertReservationConflict(() -> slotService.moveAssignment(source.getId(),
                new SlotAssignmentMoveRequest(target.getId(), ASSIGNEE, source.getVersion(), target.getVersion()),
                ASSIGNEE, slotService.resolveSlotTeamId(source.getId()), 0L));
        assertReservationConflict(() -> slotService.deleteSlot(source.getId(), slotService.resolveSlotTeamId(source.getId()), 0L));

        var noteChange = new UpdateShiftSlotRequest(null, null, null, null, null, null, "公開予約中のメモ");
        slotService.updateSlot(source.getId(), noteChange, ASSIGNEE, ignored -> { }, slotService.resolveSlotTeamId(source.getId()), 0L);
        var stored = slotRepository.findById(source.getId()).orElseThrow();
        assertThat(stored.getNote()).isEqualTo("公開予約中のメモ");
        assertThat(stored.getSlotDate()).isEqualTo(SLOT_DATE);
        assertThat(stored.getStartTime()).isEqualTo(LocalTime.of(9, 0));
        assertThat(ShiftAssignedUserIds.parse(stored.getAssignedUserIds())).containsExactly(ASSIGNEE);
        assertThat(ShiftAssignedUserIds.parse(slotRepository.findById(target.getId()).orElseThrow()
                .getAssignedUserIds())).isEmpty();

        reservations.close(schedule, GENERATION, attempt, COMMITTED);
        // 既存の割当を伴う更新は別試練。ここでは空枠で時刻変更が再開することを確かめる。
        slotService.updateSlot(target.getId(), timeChange, ASSIGNEE, ignored -> { }, slotService.resolveSlotTeamId(target.getId()), 0L);
        assertThat(slotRepository.findById(target.getId()).orElseThrow().getStartTime()).isEqualTo(LocalTime.of(10, 0));
    }

    @Test
    void activeReservationDefersMaintenancePurgeAndRestoreWithoutChangingTheirRecords() {
        long schedule = createSchedule("PUBLISHED");
        var keeper = createSlot(schedule, 9, 12, List.of(ASSIGNEE));
        var pending = createSlot(schedule, 11, 14, List.of(ASSIGNEE));
        UUID purgeAttempt = createAttempt();
        assertThat(reservations.reserve(schedule, GENERATION, purgeAttempt)).isEqualTo(ACTIVE);

        assertReservationConflict(() -> overlapWorker.purgeSchedule(schedule, SLOT_DATE));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM shift_overlap_assignment_purges WHERE schedule_id = ?",
                Integer.class, schedule)).isZero();
        assertThat(ShiftAssignedUserIds.parse(slotRepository.findById(pending.getId()).orElseThrow()
                .getAssignedUserIds())).containsExactly(ASSIGNEE);

        reservations.close(schedule, GENERATION, purgeAttempt, COMMITTED);
        assertThat(overlapWorker.purgeSchedule(schedule, SLOT_DATE).purgedPairs()).isOne();
        prepareLegacyDeletedSlot(keeper.getId());

        UUID restoreAttempt = createAttempt();
        assertThat(reservations.reserve(schedule, GENERATION, restoreAttempt)).isEqualTo(ACTIVE);
        assertReservationConflict(() -> overlapWorker.restoreSchedule(schedule, ASSIGNEE, SLOT_DATE));
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM shift_overlap_assignment_purges WHERE schedule_id = ? AND restored_at IS NULL
                """, Integer.class, schedule)).isOne();
        assertThat(ShiftAssignedUserIds.parse(slotRepository.findById(pending.getId()).orElseThrow()
                .getAssignedUserIds())).isEmpty();

        reservations.close(schedule, GENERATION, restoreAttempt, COMMITTED);
        assertThat(overlapWorker.restoreSchedule(schedule, ASSIGNEE, SLOT_DATE).restoredPairs()).isOne();
        assertThat(ShiftAssignedUserIds.parse(slotRepository.findById(pending.getId()).orElseThrow()
                .getAssignedUserIds())).containsExactly(ASSIGNEE);
    }

    /** 公開中の親表に削除済みの枠が残る旧データを用意する。 */
    private void prepareLegacyDeletedSlot(Long slotId) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                assertThat(slotRepository.softDeleteById(slotId)).isOne());
    }

    private static void assertReservationConflict(org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(BusinessException.class,
                failure -> assertThat(failure.getErrorCode()).isEqualTo(OPTIMISTIC_LOCK_CONFLICT));
    }

    @Test
    void readsOnlyLiveReservedSlotsInBusinessTimeOrderWithSlotIdAsTieBreaker() {
        long schedule = createSchedule("PUBLISHED");
        long otherSchedule = createSchedule("PUBLISHED");
        var later = createSlot(schedule, 9, 12, List.of(ASSIGNEE));
        var earlierDay = createSlot(schedule, SLOT_DATE.minusDays(1), 18, 20, List.of(ASSIGNEE));
        var firstTie = createSlot(schedule, 6, 8, List.of(ASSIGNEE, ASSIGNEE + 1));
        var secondTie = createSlot(schedule, 6, 8, List.of());
        var deleted = createSlot(schedule, 10, 12, List.of(ASSIGNEE));
        createSlot(otherSchedule, 5, 6, List.of(ASSIGNEE));
        prepareLegacyDeletedSlot(deleted.getId());
        UUID attempt = createAttempt();
        assertThat(reservations.reserve(schedule, GENERATION, attempt)).isEqualTo(ACTIVE);
        ReservationTimes before = reservationTimes(attempt);

        List<ReservedSlotInput> result = reservations.readReservedSlots(schedule, GENERATION, attempt);

        assertThat(result).extracting(ReservedSlotInput::slotId).containsExactly(
                earlierDay.getId(), firstTie.getId(), secondTie.getId(), later.getId());
        assertThat(result.get(1)).isEqualTo(new ReservedSlotInput(firstTie.getId(), SLOT_DATE,
                LocalTime.of(6, 0), LocalTime.of(8, 0), false, List.of(ASSIGNEE, ASSIGNEE + 1)));
        assertThat(result.get(2).assignedUserIds()).isEmpty();
        assertThat(reservations.readReservedSlots(schedule, GENERATION, attempt)).isEqualTo(result);
        assertThat(reservationTimes(attempt)).isEqualTo(before);
        assertThat(jdbc.queryForObject("""
                SELECT state FROM shift_publication_reservations WHERE id = UUID_TO_BIN(?)
                """, String.class, attempt.toString())).isEqualTo("ACTIVE");
        assertThat(slotRepository.findById(firstTie.getId()).orElseThrow().getVersion())
                .isEqualTo(firstTie.getVersion());
    }

    @Test
    void emptyValidReservationIsDifferentFromAnotherParentGenerationOrTerminalAttempt() {
        long schedule = createSchedule("PUBLISHED");
        long otherSchedule = createSchedule("PUBLISHED");
        UUID attempt = createAttempt();
        assertThat(reservations.reserve(schedule, GENERATION, attempt)).isEqualTo(ACTIVE);

        assertThat(reservations.readReservedSlots(schedule, GENERATION, attempt)).isEmpty();
        assertThatThrownBy(() -> reservations.readReservedSlots(schedule, GENERATION, createAttempt()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> reservations.readReservedSlots(otherSchedule, GENERATION, attempt))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> reservations.readReservedSlots(schedule, GENERATION + 1, attempt))
                .isInstanceOf(IllegalStateException.class);
        reservations.close(schedule, GENERATION, attempt, ABORTED);
        assertThatThrownBy(() -> reservations.readReservedSlots(schedule, GENERATION, attempt))
                .isInstanceOf(IllegalStateException.class);
    }

    private ShiftSlotEntity createSlot(long schedule, int startHour, int endHour, List<Long> assigned) {
        return createSlot(schedule, SLOT_DATE, startHour, endHour, assigned);
    }

    private ShiftSlotEntity createSlot(long schedule, LocalDate date, int startHour, int endHour, List<Long> assigned) {
        ShiftSlotEntity slot = slotRepository.save(ShiftSlotEntity.builder().scheduleId(schedule).slotDate(date)
                .startTime(LocalTime.of(startHour, 0)).endTime(LocalTime.of(endHour, 0)).requiredCount(2)
                .assignedUserIds(ShiftAssignedUserIds.serialize(assigned)).build());
        slots.add(slot.getId());
        return slot;
    }

    private void inNonUtcSession(Consumer<ShiftPublicationReservationService> exercise) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            String originalZone = jdbc.queryForObject("SELECT @@session.time_zone", String.class);
            jdbc.execute("SET SESSION time_zone = '-04:00'");
            try {
                assertThat(jdbc.queryForObject("SELECT @@session.time_zone", String.class)).isEqualTo("-04:00");
                // 試験がTZを変えた接続で製品SQLを実行する。REQUIRES_NEWの境界は既存のAPI試験が別途検証する。
                exercise.accept(AopTestUtils.getUltimateTargetObject(reservationService));
            } finally {
                jdbc.update("SET SESSION time_zone = ?", originalZone);
            }
        });
    }

    private Instant utcNow() {
        return jdbc.queryForObject("SELECT UTC_TIMESTAMP(6)",
                (rs, row) -> rs.getObject(1, LocalDateTime.class).toInstant(ZoneOffset.UTC));
    }

    private ReservationTimes reservationTimes(UUID attemptId) {
        return jdbc.queryForObject("""
                SELECT created_at, updated_at FROM shift_publication_reservations WHERE id = UUID_TO_BIN(?)
                """, (rs, row) -> new ReservationTimes(
                rs.getObject("created_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                rs.getObject("updated_at", LocalDateTime.class).toInstant(ZoneOffset.UTC)), attemptId.toString());
    }

    private record ReservationTimes(Instant createdAt, Instant updatedAt) {
    }

    private void assertUnavailable(long schedule, long generation) {
        UUID attempt = createAttempt();
        assertThat(reservations.reserve(schedule, generation, attempt)).isEqualTo(UNAVAILABLE);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM shift_publication_reservations WHERE id = UUID_TO_BIN(?)
                """, Integer.class, attempt.toString())).isZero();
    }

    private UUID createAttempt() {
        UUID id = UUID.randomUUID();
        attempts.add(id);
        return id;
    }

    private long createSchedule(String status) {
        if (ownedTeamId == null) {
            ownedTeamSlug = "c1821-r-" + UUID.randomUUID().toString().substring(0, 22);
            ownedTeamId = jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Long>) connection -> {
                try (var statement = connection.prepareStatement("""
                        INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, created_at, updated_at)
                        VALUES ('1821 予約試練', 'PUBLIC', 1, 0, 0, ?, NOW(), NOW())
                        """, java.sql.Statement.RETURN_GENERATED_KEYS)) {
                    statement.setString(1, ownedTeamSlug);
                    statement.executeUpdate();
                    try (var keys = statement.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new IllegalStateException("試練チームの採番失敗");
                        }
                        return keys.getLong(1);
                    }
                }
            });
        }
        Long id = jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Long>) connection -> {
            try (var statement = connection.prepareStatement("""
                    INSERT INTO shift_schedules
                        (team_id, title, period_type, start_date, end_date, status, published_at, publication_generation,
                         version, is_reminder_sent, is_reminder_sent_48h, is_low_submission_alerted, created_at, updated_at)
                    VALUES (?, '4308 予約試練', 'WEEKLY', '2026-12-07', '2026-12-13', ?, UTC_TIMESTAMP(), ?,
                            0, FALSE, FALSE, FALSE, UTC_TIMESTAMP(), UTC_TIMESTAMP())
                    """, java.sql.Statement.RETURN_GENERATED_KEYS)) {
                statement.setLong(1, ownedTeamId);
                statement.setString(2, status);
                statement.setLong(3, GENERATION);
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
