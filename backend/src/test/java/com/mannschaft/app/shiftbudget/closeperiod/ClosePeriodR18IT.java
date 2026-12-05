package com.mannschaft.app.shiftbudget.closeperiod;

import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shiftbudget.batch.ShiftBudgetConsumptionReconcileBatchService;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-260909-2152 PR-α Codex 検分 r18 の指摘（P2-1 整合バッチの取消範囲・P2-2 締めの境界照合・P2-3 遅延登録済み孤児の再選定）の
 * 再発防止（実DB・実HTTP）。
 *
 * <p>実装前の red 理由:</p>
 * <ul>
 *   <li>P2-1: 孤児整合バッチが、削除された枠を1つ含む公開中のシフト全体を整合取消へ渡し、有効な枠に残る機能 OFF 組織の
 *       旧世代 PLANNED まで取り消していた（再公開の掃除が意図的に残している行。再計上もされず残高だけが減る）。</li>
 *   <li>P2-2: 手動締めは期間キーだけを受け、確認ダイアログが表示した境界を照合しなかった。確認後に締め日が変わると、
 *       画面で確認していない範囲を確定していた。</li>
 *   <li>P2-3: 締めが PREPARED のまま止まると、印付きの孤児 PLANNED は遅延登録後も PLANNED のまま候補クエリに毎回返り、
 *       1回の処理枠を埋め続けていた。</li>
 * </ul>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-260909-2152 α Codex 検分 r18（実DB）")
class ClosePeriodR18IT extends ClosePeriodTestBase {

    @Autowired private ShiftBudgetConsumptionReconcileBatchService reconcileBatch;
    @Autowired private ShiftBudgetConsumptionRepository consumptionRepository;

    /** 既存スケジュールに勤務枠（9:00〜17:00）を1つ足す。戻り値は勤務枠 ID。 */
    private long addSlot(long scheduleId, LocalDate date, Long userId) {
        return tx.execute(s -> {
            ShiftSlotEntity slot = ShiftSlotEntity.builder().scheduleId(scheduleId).slotDate(date)
                    .startTime(LocalTime.of(9, 0)).endTime(LocalTime.of(17, 0)).requiredCount(1)
                    .assignedUserIds("[" + userId + "]").build();
            em.persist(slot);
            em.flush();
            return slot.getId();
        });
    }

    /** 公開中のまま勤務枠だけを論理削除する（ShiftSlotService.deleteSlot と同じく担当者 JSON は残す）。 */
    private void deleteSlotOnly(long slotId) {
        jdbc.update("UPDATE shift_slots SET deleted_at = NOW() WHERE id = ?", slotId);
    }

    /** 組織の F08.7 を明示的に OFF にする（budget_configs.shift_budget_enabled = FALSE）。 */
    private void disableShiftBudget(Long org) {
        jdbc.update("INSERT INTO budget_configs (scope_type, scope_id, auto_record_payments, budget_warning_threshold, "
                + "budget_critical_threshold, shift_budget_enabled, version, created_at, updated_at) "
                + "VALUES ('ORGANIZATION', ?, 1, 80, 95, FALSE, 0, NOW(), NOW())", org);
    }

    /** 整合バッチを、取消が0件になるまで回す（他試験の残骸で1回の上限を超えても対象へ届くように）。 */
    private void reconcileUntilQuiet() {
        for (int i = 0; i < 20 && reconcileBatch.reconcileOrphanConsumptions() > 0; i++) {
            // 収束待ち
        }
    }

    private List<Long> orphanCandidateShiftIds() {
        return consumptionRepository.findShiftsWithOrphanPlannedConsumptions(100_000).stream()
                .map(ShiftBudgetConsumptionRepository.OrphanConsumptionShiftRow::getShiftId).toList();
    }

    // ───────────────────────── P2-1 ─────────────────────────

    @Test
    @DisplayName("r18 P2-1 公開中シフトの整合バッチは削除された枠の消化だけを取り消し、有効な枠に残る機能 OFF 組織の旧世代 PLANNED は残す")
    void 公開中シフトの整合バッチは削除された枠の消化だけを取り消す() {
        Long allocationId = allocation(d("2026-04-01"), d("2026-05-31"));
        Long worker2 = worker(teamId, orgId);
        long[] s = shift(d("2026-04-10"), workerId);
        long deletedSlot = addSlot(s[0], d("2026-04-11"), worker2);
        publish(s[0]);
        assertThat(consumedAmount(allocationId)).isEqualByComparingTo("16000");

        // 組織が機能を OFF にした後の再公開で、公開世代だけが進んだ状態（再公開の掃除は OFF 組織の旧世代 PLANNED を意図的に残す）
        disableShiftBudget(orgId);
        jdbc.update("UPDATE shift_schedules SET publication_generation = publication_generation + 1 WHERE id = ?", s[0]);
        // 公開中のまま無関係な枠を1つ削除する
        deleteSlotOnly(deletedSlot);

        reconcileUntilQuiet();

        assertThat(liveStatus(deletedSlot, worker2)).as("削除された枠の消化は取り消す").isNull();
        assertThat(liveStatus(s[1], workerId)).as("有効な枠の旧世代 PLANNED は残す").isEqualTo("PLANNED");
        assertThat(consumedAmount(allocationId)).as("減算は削除された枠の分だけ").isEqualByComparingTo("8000");
    }

    @Test
    @DisplayName("r18 P2-1 機能が有効な組織でも、公開中シフトの整合バッチは担当中の有効な枠の消化に触れない")
    void 有効組織でも有効な枠の消化は残す() {
        Long allocationId = allocation(d("2026-04-01"), d("2026-05-31"));
        Long worker2 = worker(teamId, orgId);
        long[] s = shift(d("2026-04-10"), workerId);
        long deletedSlot = addSlot(s[0], d("2026-04-11"), worker2);
        publish(s[0]);
        deleteSlotOnly(deletedSlot);

        reconcileUntilQuiet();

        assertThat(liveStatus(deletedSlot, worker2)).isNull();
        assertThat(liveStatus(s[1], workerId)).isEqualTo("PLANNED");
        assertThat(consumedAmount(allocationId)).isEqualByComparingTo("8000");
    }

    // ───────────────────────── P2-3 ─────────────────────────

    @Test
    @DisplayName("r18 P2-3 締めが PREPARED で止まり遅延登録済みの孤児消化は、初回は遅延登録し、以後は整合バッチの候補に選び直さない")
    void 遅延登録済みの孤児消化は候補に選び直さない() throws Exception {
        Long allocationId = allocation(d("2026-04-01"), d("2026-05-31"));
        Long worker2 = worker(teamId, orgId);
        long[] s = shift(d("2026-04-10"), workerId);
        long orphanSlot = addSlot(s[0], d("2026-04-11"), worker2);
        publish(s[0]);
        // 同じ割当の 5月の勤務（4月の締めの印は付かない。後でアーカイブしてすぐ取り消せる孤児にする）
        long[] other = worked(d("2026-05-10"), workerId);

        doThrow(new IllegalStateException("r18: Post 前に停止")).when(journal).post(any());
        close("2026-04");
        Mockito.reset(journal);
        assertThat(closeEvents(allocationId)).extracting(e -> e.get("state")).containsExactly("PREPARED");
        assertThat(markedCount(allocationId)).as("4月の2件に印").isEqualTo(2);

        deleteSlotOnly(orphanSlot);
        jdbc.update("UPDATE shift_schedules SET status = 'ARCHIVED' WHERE id = ?", other[0]);
        assertThat(orphanCandidateShiftIds()).as("前提: どちらも孤児の候補").contains(s[0], other[0]);

        reconcileUntilQuiet();

        assertThat(deferrals(s[0])).as("初回は遅延登録する").extracting(r -> r.get("state")).containsExactly("PENDING");
        assertThat(liveStatus(orphanSlot, worker2)).as("PREPARED 中は取り消さない").isEqualTo("PLANNED");
        assertThat(liveStatus(other[1], workerId)).as("すぐ取り消せる孤児は取り消す").isNull();
        assertThat(orphanCandidateShiftIds()).as("遅延登録済みの孤児だけのシフトは候補に選び直さない").doesNotContain(s[0]);
    }

    // ───────────────────────── P2-2 ─────────────────────────

    /** 15日締めを 2026-03 から適用する（2026-05＝4/16〜5/15）。 */
    private void fifteenthClosing() throws Exception {
        today(d("2026-02-01"));
        setClosingDay(15, "2026-03");
        today(DEFAULT_TODAY);
    }

    private long fixedPeriodCount() {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM shift_budget_close_periods WHERE organization_id = ?",
                Long.class, orgId);
        return n == null ? 0 : n;
    }

    @Test
    @DisplayName("r18 P2-2 確認ダイアログの表示後に締め日が変わったら、何も書き込まずに 409 SHIFT_BUDGET_034。読み直した境界で送り直せば締まる")
    void 確認後に締め日が変わったら034で何も書き込まない() throws Exception {
        fifteenthClosing();
        Long allocationId = allocation(d("2026-04-16"), d("2026-05-31"));
        long[] s = worked(d("2026-05-01"), workerId);
        today(d("2026-05-15"));
        // 画面は 2026-05 を 4/16〜5/15 として表示した。その後、別の管理者が 2026-05 から14日締めへ変更した
        setClosingDay(14, "2026-05");

        closeExpecting(adminId, orgId, "2026-05", d("2026-04-16"), d("2026-05-15"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("SHIFT_BUDGET_034"));

        assertThat(liveStatus(s[1], workerId)).isEqualTo("PLANNED");
        assertThat(closeEvents(allocationId)).isEmpty();
        assertThat(journals(allocationId)).isEmpty();
        assertThat(fixedPeriodCount()).as("期間行も確定しない").isZero();

        closeExpecting(adminId, orgId, "2026-05", d("2026-04-16"), d("2026-05-14")).andExpect(status().isOk());
        assertThat(liveStatus(s[1], workerId)).isEqualTo("CONFIRMED");
        assertThat(journals(allocationId)).hasSize(1);
    }

    @Test
    @DisplayName("r18 P2-2 締め日変更と直列化する期間の確定の直前に変更が割り込んでも、境界の照合で 409 SHIFT_BUDGET_034（書き込み0）")
    void 確定直前の締め日変更割り込みも034() throws Exception {
        fifteenthClosing();
        Long allocationId = allocation(d("2026-04-16"), d("2026-05-31"));
        long[] s = worked(d("2026-05-01"), workerId);
        today(d("2026-05-15"));
        AtomicInteger interrupted = new AtomicInteger();
        doAnswer(inv -> {
            if (interrupted.getAndIncrement() == 0) {
                setClosingDay(14, "2026-05");
            }
            return null;
        }).when(hooks).beforeEnsureFixed(anyLong(), any());

        closeExpecting(adminId, orgId, "2026-05", d("2026-04-16"), d("2026-05-15"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("SHIFT_BUDGET_034"));

        assertThat(interrupted.get()).as("割り込みフックが呼ばれた").isPositive();
        assertThat(liveStatus(s[1], workerId)).isEqualTo("PLANNED");
        assertThat(closeEvents(allocationId)).isEmpty();
        assertThat(journals(allocationId)).isEmpty();
        assertThat(fixedPeriodCount()).as("期間行も確定しない").isZero();
    }

    @Test
    @DisplayName("r18 P2-2 確認した境界（expected_period_start／expected_period_end）の無い手動締めは 400（書き込み0）")
    void 境界の無い手動締めは400() throws Exception {
        Long allocationId = allocation(d("2026-04-01"), d("2026-04-30"));
        long[] s = worked(d("2026-04-10"), workerId);

        closeExpecting(adminId, orgId, "2026-04", null, null).andExpect(status().isBadRequest());
        closeExpecting(adminId, orgId, "2026-04", d("2026-04-01"), null).andExpect(status().isBadRequest());

        assertThat(liveStatus(s[1], workerId)).isEqualTo("PLANNED");
        assertThat(closeEvents(allocationId)).isEmpty();
    }
}
