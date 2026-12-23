package com.mannschaft.app.shiftbudget.closecorrection;

import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService.RecordResult;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.ExecutionKey;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.OperationKey;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationCleanup;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationCleanup.DeferralOrganizationSelection;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationCleanup.OrganizationSelection;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationRecord;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationRecord.Input;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationRecord.SlotInput;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationRecord.SlotRate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-260909-2152: main（CMP-261203-1416）の予約経路の公開（勤務枠の予約の下で予算所有の行だけを書く経路）でも、
 * 締め後訂正の状態を listener 経路と同じ規則で反映する（実DB・実HTTP）。
 *
 * <p>予約経路はシフトの公開（{@code ShiftScheduleService} → {@code ShiftBudgetPublicationRequestedEvent} →
 * {@code ShiftBudgetPublicationExecutionService}）が実際に通る経路で、勤務枠×人ごとに予定（PLANNED）を記録・取消する。
 * 締め後追加（ADD）・訂正で取り消した原明細と同じ勤務枠×人に重なりうる。</p>
 *
 * <ul>
 *   <li>試練81: ADD 済みの勤務枠×人に予約経路で記録しても、予定を二重に計上しない（勤務枠ごと・担当者ごとの両経路）。</li>
 *   <li>試練82: 訂正で取り消した原明細を予約経路の整合取消（締め待ち回収）で取り消しても、締め後の取消を促す
 *       失敗イベント（CANCEL_AFTER_CLOSE）を残さない（取り消していない原明細には残す）。</li>
 *   <li>試練83: ADD だけで計上した勤務は、予約経路の整合取消で締め後の取消を促す失敗イベントを残す。</li>
 *   <li>試練84: 予約経路の勤務枠の記録が保持する閾値到達時点の消化額は、訂正後の値で判定する。</li>
 * </ul>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-260909-2152 予約経路の公開と締め後訂正（実DB・実HTTP）")
class MonthlyCloseCorrectionReservedPathIT extends MonthlyCloseCorrectionTestBase {

    private static final YearMonth APRIL = YearMonth.of(2026, 4);
    private static final long GENERATION = 1;

    @Autowired private ShiftBudgetReservedPublicationRecord reservedRecord;
    @Autowired private ShiftBudgetReservedPublicationCleanup reservedCleanup;
    @Autowired private DataSource dataSource;

    private final List<Long> schedulesUsed = new ArrayList<>();
    private boolean ownJournal;

    @BeforeEach
    void publicationSchema() {
        // 共通MySQL基底はFlyway無効。予約・操作記録の表は製品DDLで用意する（ShiftBudgetPublicationDeferralReconciliationIT と同じ）
        if (jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.table_constraints
                WHERE constraint_schema = DATABASE() AND table_name = 'shift_publication_reservations'
                  AND constraint_name = 'uq_shift_publication_reservations_active_schedule_id'
                """, Integer.class) == 0) {
            if (tableExists("shift_publication_reservations")) {
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM shift_publication_reservations", Long.class))
                        .isZero();
                jdbc.execute("DROP TABLE shift_publication_reservations");
            }
            apply("db/migration/V290.20261208044200__create_shift_publication_reservations.sql");
        }
        if (!tableExists("shift_budget_publication_operations")) {
            apply("db/migration/V304.20261208044533__create_shift_budget_publication_operations.sql");
            ownJournal = true;
        }
    }

    @AfterEach
    void cleanPublication() {
        for (Long schedule : schedulesUsed) {
            jdbc.update("DELETE FROM shift_budget_publication_operations WHERE shift_schedule_id = ?", schedule);
            jdbc.update("DELETE FROM shift_budget_publication_executions WHERE shift_schedule_id = ?", schedule);
            jdbc.update("DELETE FROM shift_publication_reservations WHERE shift_schedule_id = ?", schedule);
        }
        if (ownJournal) {
            apply("db/rollback/V304.20261208044533_rollback.sql");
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

    /** 4/1〜5/31 の割当（締めは期間終了後の業務日で行う）。 */
    private Long aprilMayAllocation(String allocated) {
        today(LocalDate.of(2026, 7, 1));
        Long allocationId = allocation(allocated);
        jdbc.update("UPDATE shift_budget_allocations SET period_start = ?, period_end = ? WHERE id = ?",
                LocalDate.of(2026, 4, 1), LocalDate.of(2026, 5, 31), allocationId);
        hourlyRate(workerId, teamId, "1000", LocalDate.of(2026, 1, 1));
        return allocationId;
    }

    private long slotOf(Long consumptionId) {
        return jdbc.queryForObject("SELECT slot_id FROM shift_budget_consumptions WHERE id = ?", Long.class, consumptionId);
    }

    private long scheduleOf(long slotId) {
        return jdbc.queryForObject("SELECT schedule_id FROM shift_slots WHERE id = ?", Long.class, slotId);
    }

    /** 予約経路の対象にする公開世代を固定する。 */
    private long reservable(long scheduleId) {
        jdbc.update("UPDATE shift_schedules SET publication_generation = ? WHERE id = ?", GENERATION, scheduleId);
        schedulesUsed.add(scheduleId);
        return scheduleId;
    }

    private int liveRows(long slotId, Long userId, String status) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM shift_budget_consumptions WHERE slot_id = ? AND user_id = ? "
                + "AND status = ? AND deleted_at IS NULL", Integer.class, slotId, userId, status);
    }

    private int cancelAfterCloseNotes(long slotId, Long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM shift_budget_failed_events WHERE organization_id = ? "
                + "AND event_type = 'MONTHLY_CLOSE' AND JSON_UNQUOTE(JSON_EXTRACT(payload, '$.operation')) = 'CANCEL_AFTER_CLOSE' "
                + "AND JSON_EXTRACT(payload, '$.slot_id') = ? AND JSON_EXTRACT(payload, '$.user_id') = ?",
                Integer.class, orgId, slotId, userId);
    }

    /** 予約経路の締め待ち回収（整合取消）を、担当から外した勤務枠のスケジュールで走らせる。 */
    private void unassignAndReconcile(long slotId) {
        long scheduleId = reservable(scheduleOf(slotId));
        jdbc.update("UPDATE shift_slots SET assigned_user_ids = '[]' WHERE id = ?", slotId);
        reservedCleanup.executePlannedDeferral(new ExecutionKey(UUID.randomUUID(), scheduleId, GENERATION),
                planned -> new DeferralOrganizationSelection(Set.of(orgId), Set.of(orgId)));
    }

    /** 予約経路の公開の実行（清掃を確定してから、同じ実行で記録する。公開の実行サービスと同じ順序）。 */
    private UUID cleanedExecution(long scheduleId) {
        UUID executionId = UUID.randomUUID();
        reservedCleanup.executePlanned(new ExecutionKey(executionId, scheduleId, GENERATION),
                slots -> new OrganizationSelection(Set.of(orgId), false));
        return executionId;
    }

    /** 4月の締め後に、4/25 の勤務を追加（ADD）してから勤務枠を未締めの 5/12 へ移す。 */
    private long[] addedSlotMovedToMay(Long allocationId) throws Exception {
        planned(allocationId, workerId, "1000", "4", LocalDate.of(2026, 4, 10));
        closePeriod(APRIL);
        long[] slot = publishedSlot(teamId, LocalDate.of(2026, 4, 25), LocalTime.of(9, 0), LocalTime.of(11, 0), workerId);
        postCorrection(adminId, orgId, allocationId, "2026-04", add(workerId, LocalDate.of(2026, 4, 25), slot[1], slot[0],
                "2", "1000", 0, "締め後に公開された勤務の追加")).andExpect(status().isCreated());
        jdbc.update("UPDATE shift_slots SET slot_date = ? WHERE id = ?", LocalDate.of(2026, 5, 12), slot[1]);
        reservable(slot[0]);
        return slot;
    }

    @Test
    @DisplayName("試練81 ADD 済みの勤務枠×人を予約経路（勤務枠ごと）で記録しても、予定を二重に計上しない")
    void 試練81_勤務枠ごとの予約経路はADD済みを計上しない() throws Exception {
        Long allocationId = aprilMayAllocation("90000");
        long[] slot = addedSlotMovedToMay(allocationId);

        var result = reservedRecord.executeSlot(OperationKey.slot(cleanedExecution(slot[0]), slot[0], GENERATION, slot[1]),
                teamId, (date, users) -> Optional.of(new SlotInput(allocationId, orgId,
                        List.of(new SlotRate(workerId, new BigDecimal("1000"))))));

        assertThat(liveRows(slot[1], workerId, "PLANNED")).as("ADD 済みの勤務に予定を重ねない").isZero();
        assertThat(result.recordCounts()).containsOnlyKeys(RecordResult.SKIPPED_COUNTED);
    }

    @Test
    @DisplayName("試練81b ADD 済みの勤務枠×人を予約経路（担当者ごと）で記録しても、予定を二重に計上しない")
    void 試練81b_担当者ごとの予約経路はADD済みを計上しない() throws Exception {
        Long allocationId = aprilMayAllocation("90000");
        long[] slot = addedSlotMovedToMay(allocationId);

        var result = reservedRecord.execute(OperationKey.record(cleanedExecution(slot[0]), slot[0], GENERATION, slot[1], workerId),
                teamId, date -> Optional.of(new Input(allocationId, orgId, new BigDecimal("1000"))));

        assertThat(liveRows(slot[1], workerId, "PLANNED")).as("ADD 済みの勤務に予定を重ねない").isZero();
        assertThat(result.recordResult()).isEqualTo(RecordResult.SKIPPED_COUNTED);
    }

    @Test
    @DisplayName("試練82 訂正で取り消した原明細を予約経路の整合取消で取り消しても、締め後の取消を促さない（取り消していない原明細には促す）")
    void 試練82_取り消した原明細には予約経路でも締め後の取消を促さない() throws Exception {
        Long allocationId = aprilMayAllocation("90000");
        Long cancelled = planned(allocationId, workerId, "1000", "8", LocalDate.of(2026, 4, 25));
        Long other = newUser();
        hourlyRate(other, teamId, "1000", LocalDate.of(2026, 1, 1));
        Long kept = planned(allocationId, other, "1000", "4", LocalDate.of(2026, 4, 26));
        closePeriod(APRIL);
        postCorrection(adminId, orgId, allocationId, "2026-04", cancel(cancelled, 0, "勤務の取消"))
                .andExpect(status().isCreated());

        unassignAndReconcile(slotOf(cancelled));
        unassignAndReconcile(slotOf(kept));

        assertThat(cancelAfterCloseNotes(slotOf(cancelled), workerId)).as("訂正で取り消し済み").isZero();
        assertThat(cancelAfterCloseNotes(slotOf(kept), other)).as("生きている確定明細").isEqualTo(1);
    }

    @Test
    @DisplayName("試練83 ADD だけで計上した勤務を予約経路の整合取消で担当から外すと、締め後の取消を促す")
    void 試練83_ADDだけの勤務は予約経路でも締め後の取消を促す() throws Exception {
        Long allocationId = aprilMayAllocation("90000");
        planned(allocationId, workerId, "1000", "4", LocalDate.of(2026, 4, 10));
        closePeriod(APRIL);
        long[] slot = publishedSlot(teamId, LocalDate.of(2026, 4, 25), LocalTime.of(9, 0), LocalTime.of(11, 0), workerId);
        postCorrection(adminId, orgId, allocationId, "2026-04", add(workerId, LocalDate.of(2026, 4, 25), slot[1], slot[0],
                "2", "1000", 0, "締め後に公開された勤務の追加")).andExpect(status().isCreated());

        unassignAndReconcile(slot[1]);

        assertThat(cancelAfterCloseNotes(slot[1], workerId)).isEqualTo(1);
    }

    @Test
    @DisplayName("試練84 予約経路の勤務枠の記録の閾値は、訂正後の消化額で判定する（訂正で取り消した 8000 円を数えない）")
    void 試練84_予約経路の閾値は訂正後の値() throws Exception {
        Long allocationId = aprilMayAllocation("10000");
        Long line = planned(allocationId, workerId, "1000", "8", LocalDate.of(2026, 4, 25));
        closePeriod(APRIL);
        postCorrection(adminId, orgId, allocationId, "2026-04", cancel(line, 0, "勤務の取消"))
                .andExpect(status().isCreated());
        long[] slot = publishedSlot(teamId, LocalDate.of(2026, 5, 12), LocalTime.of(9, 0), LocalTime.of(10, 0), workerId);
        reservable(slot[0]);

        var result = reservedRecord.executeSlot(OperationKey.slot(cleanedExecution(slot[0]), slot[0], GENERATION, slot[1]),
                teamId, (date, users) -> Optional.of(new SlotInput(allocationId, orgId,
                        List.of(new SlotRate(workerId, new BigDecimal("1000"))))));

        assertThat(result.recordCounts()).containsEntry(RecordResult.RECORDED, 1);
        assertThat(result.firstThresholdAmounts()).as("訂正後の消化額は 1000 円（10%）で、どの閾値にも届かない").isEmpty();
    }
}
