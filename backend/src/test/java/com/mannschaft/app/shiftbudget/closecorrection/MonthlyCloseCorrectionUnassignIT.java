package com.mannschaft.app.shiftbudget.closecorrection;

import com.mannschaft.app.shift.event.ShiftPublishedEvent;
import com.mannschaft.app.shiftbudget.listener.ShiftBudgetConsumptionRecordListener;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetAssignmentRemovalService;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.YearMonth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-260909-2152 Codex r10: 締めごとの再確定（V307）と締め後訂正を、割当解除の後始末と公開失効・担当外の整合取消に反映する
 * （実DB・実HTTP）。
 *
 * <ul>
 *   <li>試練79（P1）: 訂正で取り消した原明細の勤務枠が別の期間で再び確定すると、同じ勤務枠×人に CONFIRMED が2件残る。
 *       割当解除の後始末の件数（{@link ShiftBudgetAssignmentRemovalService#countConfirmedForUnassignedUser}）は非一意の例外に
 *       ならず、取り消した原明細を数えない。締め後追加（ADD）だけで計上した勤務は数える。</li>
 *   <li>試練80（P2）: 公開失効の整合取消は、訂正で取り消した原明細に締め後の取消を促す失敗イベントを残さず、ADD だけで
 *       計上した勤務には残す。</li>
 * </ul>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-260909-2152 Codex r10 締めごとの再確定・締め後訂正と割当解除・公開失効（実DB・実HTTP）")
class MonthlyCloseCorrectionUnassignIT extends MonthlyCloseCorrectionTestBase {

    private static final YearMonth APRIL = YearMonth.of(2026, 4);
    private static final YearMonth MAY = YearMonth.of(2026, 5);

    @Autowired private ShiftBudgetConsumptionRecordListener recordListener;
    @Autowired private ShiftBudgetAssignmentRemovalService removalService;
    @Autowired private ShiftBudgetConsumptionService consumptionService;

    /** 4/1〜5/31 の割当（締めは期間終了後の業務日で行う）。 */
    private Long aprilMayAllocation() {
        today(LocalDate.of(2026, 7, 1));
        Long allocationId = allocation("90000");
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

    /** 勤務枠×人の CANCEL_AFTER_CLOSE の失敗イベントの件数。 */
    private int cancelAfterCloseNotes(long slotId, Long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM shift_budget_failed_events WHERE organization_id = ? "
                + "AND event_type = 'MONTHLY_CLOSE' AND JSON_UNQUOTE(JSON_EXTRACT(payload, '$.operation')) = 'CANCEL_AFTER_CLOSE' "
                + "AND JSON_EXTRACT(payload, '$.slot_id') = ? AND JSON_EXTRACT(payload, '$.user_id') = ?",
                Integer.class, orgId, slotId, userId);
    }

    /** シフトの公開を失効させ（アーカイブ）、整合取消を走らせる。 */
    private void archiveAndReconcile(long scheduleId) {
        jdbc.update("UPDATE shift_schedules SET status = 'ARCHIVED' WHERE id = ?", scheduleId);
        consumptionService.cancelForShift(scheduleId, Long.MAX_VALUE);
    }

    @Test
    @DisplayName("試練79 Codex r10 P1 訂正で取り消した原明細は、割当解除の後始末の件数に数えない（締め後 1、取消後 0）")
    void 試練79_取り消した原明細は数えない() throws Exception {
        Long allocationId = aprilMayAllocation();
        Long line = planned(allocationId, workerId, "1000", "8", LocalDate.of(2026, 4, 25));
        long slotId = slotOf(line);
        closePeriod(APRIL);
        assertThat(removalService.countConfirmedForUnassignedUser(slotId, workerId)).isEqualTo(1);

        postCorrection(adminId, orgId, allocationId, "2026-04", cancel(line, 0, "4月の勤務を取消（実は5月の勤務）"))
                .andExpect(status().isCreated());
        assertThat(removalService.countConfirmedForUnassignedUser(slotId, workerId))
                .as("訂正で取り消した原明細は数えない").isZero();
    }

    @Test
    @DisplayName("試練79c Codex r10 P1 取り消した原明細の勤務枠が 5月に再び確定して同じ勤務枠×人に CONFIRMED が2件並んでも、"
            + "割当解除の後始末の件数は非一意の例外にならず、生きている 5月の確定明細だけを数える")
    void 試練79c_CONFIRMEDが2件並んでも例外にならない() throws Exception {
        Long allocationId = aprilMayAllocation();
        Long line = planned(allocationId, workerId, "1000", "8", LocalDate.of(2026, 4, 25));
        long slotId = slotOf(line);
        long scheduleId = scheduleOf(slotId);
        closePeriod(APRIL);
        postCorrection(adminId, orgId, allocationId, "2026-04", cancel(line, 0, "4月の勤務を取消（実は5月の勤務）"))
                .andExpect(status().isCreated());

        jdbc.update("UPDATE shift_slots SET slot_date = ? WHERE id = ?", LocalDate.of(2026, 5, 12), slotId);
        long generation = jdbc.queryForObject("SELECT publication_generation FROM shift_schedules WHERE id = ?",
                Long.class, scheduleId);
        recordListener.onShiftPublished(new ShiftPublishedEvent(scheduleId, teamId, adminId, null, generation));
        closePeriod(MAY);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM shift_budget_consumptions WHERE slot_id = ? AND user_id = ? "
                + "AND status = 'CONFIRMED' AND deleted_at IS NULL", Integer.class, slotId, workerId)).isEqualTo(2);

        assertThat(removalService.countConfirmedForUnassignedUser(slotId, workerId))
                .as("CONFIRMED が2件並んでも非一意の例外にならず、生きている 5月の確定明細だけを数える").isEqualTo(1);
    }

    @Test
    @DisplayName("試練79b Codex r10 P1 締め後追加（ADD）だけで計上した勤務は、割当解除の後始末の件数に数える")
    void 試練79b_ADDだけで計上した勤務を数える() throws Exception {
        Long allocationId = aprilMayAllocation();
        planned(allocationId, workerId, "1000", "4", LocalDate.of(2026, 4, 10));
        closePeriod(APRIL);
        long[] slot = publishedSlot(teamId, LocalDate.of(2026, 4, 25), LocalTime.of(9, 0), LocalTime.of(11, 0), workerId);
        assertThat(removalService.countConfirmedForUnassignedUser(slot[1], workerId)).isZero();

        postCorrection(adminId, orgId, allocationId, "2026-04", add(workerId, LocalDate.of(2026, 4, 25), slot[1], slot[0],
                "2", "1000", 0, "締め後に公開された勤務の追加")).andExpect(status().isCreated());

        assertThat(removalService.countConfirmedForUnassignedUser(slot[1], workerId)).isEqualTo(1);
    }

    @Test
    @DisplayName("試練80 Codex r10 P2 訂正で取り消した原明細の勤務を公開失効させても、締め後の取消を促す失敗イベントを残さない"
            + "（取り消していない原明細には残す）")
    void 試練80_取り消した原明細には締め後の取消を促さない() throws Exception {
        Long allocationId = aprilMayAllocation();
        Long cancelled = planned(allocationId, workerId, "1000", "8", LocalDate.of(2026, 4, 25));
        Long other = newUser();
        hourlyRate(other, teamId, "1000", LocalDate.of(2026, 1, 1));
        Long kept = planned(allocationId, other, "1000", "4", LocalDate.of(2026, 4, 26));
        closePeriod(APRIL);
        postCorrection(adminId, orgId, allocationId, "2026-04", cancel(cancelled, 0, "勤務の取消"))
                .andExpect(status().isCreated());

        archiveAndReconcile(scheduleOf(slotOf(cancelled)));
        archiveAndReconcile(scheduleOf(slotOf(kept)));

        assertThat(cancelAfterCloseNotes(slotOf(cancelled), workerId)).as("訂正で取り消し済み").isZero();
        assertThat(cancelAfterCloseNotes(slotOf(kept), other)).as("生きている確定明細").isEqualTo(1);
    }

    @Test
    @DisplayName("試練80b Codex r10 P2 締め後追加（ADD）だけで計上した勤務を公開失効させると、締め後の取消を促す失敗イベントを残す")
    void 試練80b_ADDだけで計上した勤務にも締め後の取消を促す() throws Exception {
        Long allocationId = aprilMayAllocation();
        planned(allocationId, workerId, "1000", "4", LocalDate.of(2026, 4, 10));
        closePeriod(APRIL);
        long[] slot = publishedSlot(teamId, LocalDate.of(2026, 4, 25), LocalTime.of(9, 0), LocalTime.of(11, 0), workerId);
        postCorrection(adminId, orgId, allocationId, "2026-04", add(workerId, LocalDate.of(2026, 4, 25), slot[1], slot[0],
                "2", "1000", 0, "締め後に公開された勤務の追加")).andExpect(status().isCreated());

        archiveAndReconcile(slot[0]);

        assertThat(cancelAfterCloseNotes(slot[1], workerId)).isEqualTo(1);
    }
}
