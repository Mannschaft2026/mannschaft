package com.mannschaft.app.shiftbudget.closecorrection;

import com.mannschaft.app.budget.BudgetApprovalStatus;
import com.mannschaft.app.budget.BudgetTransactionType;
import com.mannschaft.app.budget.entity.BudgetTransactionEntity;
import com.mannschaft.app.shift.event.ShiftPublishedEvent;
import com.mannschaft.app.shiftbudget.ShiftBudgetConsumptionStatus;
import com.mannschaft.app.shiftbudget.listener.ShiftBudgetConsumptionRecordListener;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-260909-2152 試練42〜44（AC22（改）複数の締め期間にまたがる割当。確定設計 r12 §11「試練の置き換え」）。
 *
 * <p>締めの単位は α（#4615）で組織の締め期間になった。締めは勤務日（勤務枠の現在の日付）で期間に振り分け、
 * 締めた明細は消化行の {@code close_event_id} で特定する。β の訂正・追加は「締め期間キー」単位で行い、
 * 別の期間の締めの明細は対象にしない。印の無い旧締め（α の移行が LEGACY_IMPORT として取り込む）が2回ある割当は
 * 期間を特定できないため BUDGET_033（409）で、変更は0。</p>
 *
 * <p>red の理由（β 未実装）: 訂正・追加・取消・履歴の「期間化」（締め記録 (a) の仕訳日を期間の仕訳日＝
 * min(締め日, 割当終了日) にする、ADD の勤務日を期間の範囲で検証する）が未実装。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-260909-2152 複数の締め期間にまたがる割当の締め後訂正（実DB・実HTTP）")
class MonthlyCloseCorrectionMultiMonthIT extends MonthlyCloseCorrectionTestBase {

    @Autowired private DataSource dataSource;
    @Autowired private ShiftBudgetConsumptionRecordListener recordListener;

    private static final YearMonth APRIL = YearMonth.of(2026, 4);
    private static final YearMonth MAY = YearMonth.of(2026, 5);

    /** 指定期間の割当（キャッシュは 0）。 */
    private Long allocationBetween(String allocated, LocalDate start, LocalDate end) {
        Long allocationId = allocation(allocated);
        jdbc.update("UPDATE shift_budget_allocations SET period_start = ?, period_end = ? WHERE id = ?",
                start, end, allocationId);
        return allocationId;
    }

    /** 締め日を設定する（0＝末日は既定のまま）。適用開始 2026-04 より前の業務日で変更し、締めは期間終了後の業務日で行う。 */
    private void closingDay(int day) {
        if (day != 0) {
            today(LocalDate.of(2026, 3, 1));
            setClosingDay(day, "2026-04");
        }
        today(LocalDate.of(2026, 7, 1));
    }

    private int recordCount(Long allocationId, String periodKey) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM budget_monthly_close_records "
                + "WHERE allocation_id = ? AND target_month = ?", Integer.class, allocationId, periodKey);
        return n == null ? 0 : n;
    }

    private int correctionCount(Long allocationId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM budget_monthly_close_corrections c "
                + "JOIN budget_monthly_close_records r ON r.id = c.close_record_id WHERE r.allocation_id = ?",
                Integer.class, allocationId);
        return n == null ? 0 : n;
    }

    private String closeEventOf(Long consumptionId) {
        List<String> key = jdbc.queryForList("SELECT e.target_month FROM shift_budget_consumptions c "
                + "JOIN shift_budget_monthly_close_events e ON e.id = c.close_event_id WHERE c.id = ?",
                String.class, consumptionId);
        return key.isEmpty() ? null : key.get(0);
    }

    private org.springframework.test.web.servlet.ResultActions correct(Long allocationId, String periodKey,
                                                                       Map<String, Object> body) throws Exception {
        return postCorrection(adminId, orgId, allocationId, periodKey, body);
    }

    @ParameterizedTest(name = "締め日={0}（0＝末日）")
    @ValueSource(ints = {0, 15})
    @DisplayName("試練42 AC22（改） 4/1〜6/30 の割当・勤務 4/10, 4/20, 5/20, 6/10 で 2026-04・2026-05 を締め、"
            + "2026-04 の締めの明細だけを訂正できる。別期間の明細の訂正は 404 BUDGET_027 で変更0")
    void 試練42_締め期間ごとに締めた明細だけを訂正できる(int day) throws Exception {
        closingDay(day);
        boolean monthEnd = day == 0;
        Long allocationId = allocationBetween("90000", LocalDate.of(2026, 4, 1), LocalDate.of(2026, 6, 30));
        Long apr10 = planned(allocationId, workerId, "1200", "4", LocalDate.of(2026, 4, 10));
        Long apr20 = planned(allocationId, workerId, "1300", "4", LocalDate.of(2026, 4, 20));
        Long may20 = planned(allocationId, workerId, "1500", "2", LocalDate.of(2026, 5, 20));
        Long jun10 = planned(allocationId, workerId, "1100", "2", LocalDate.of(2026, 6, 10));
        closePeriod(APRIL);
        closePeriod(MAY);

        // 期間への振り分け（月末締め: 4月=4/10・4/20、5月=5/20。15日締め: 4月(3/16〜4/15)=4/10、5月(4/16〜5/15)=4/20）
        assertThat(closeEventOf(apr10)).isEqualTo("2026-04");
        assertThat(closeEventOf(apr20)).isEqualTo(monthEnd ? "2026-04" : "2026-05");
        assertThat(closeEventOf(may20)).isEqualTo(monthEnd ? "2026-05" : null);
        assertThat(closeEventOf(jun10)).as("6月の勤務はどちらの締めにも入らない").isNull();
        List<Map<String, Object>> originals = journals(allocationId, SOURCE_MONTHLY);
        assertThat(originals).hasSize(2);
        assertThat(originals).extracting(j -> j.get("transaction_date").toString())
                .containsExactlyInAnyOrder(monthEnd ? "2026-04-30" : "2026-04-15",
                        monthEnd ? "2026-05-31" : "2026-05-15");

        List<Map<String, Object>> consumptionsBefore = consumptionRows(allocationId);
        Long otherPeriodLine = monthEnd ? may20 : apr20;

        correct(allocationId, "2026-04", modify(apr10, "1.5", "1200", 0, "2026-04 の締めの訂正"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.kind").value("MODIFY"))
                .andExpect(jsonPath("$.data.revision").value(1));

        assertThat(recordCount(allocationId, "2026-04")).isEqualTo(1);
        assertThat(recordCount(allocationId, "2026-05")).as("2026-05 の締め記録は作られない").isZero();
        assertThat(consumptionRows(allocationId)).as("元消化行は不変").isEqualTo(consumptionsBefore);
        assertThat(journals(allocationId, SOURCE_MONTHLY)).as("原月次仕訳は不変").isEqualTo(originals);
        List<Map<String, Object>> deltas = journals(allocationId, SOURCE_CORRECTION);
        assertThat(deltas).hasSize(1);
        assertThat((BigDecimal) deltas.get(0).get("amount")).isEqualByComparingTo("-3000");
        assertThat(deltas.get(0).get("transaction_date").toString()).as("差額仕訳は当該期間の仕訳日")
                .isEqualTo(monthEnd ? "2026-04-30" : "2026-04-15");

        // 2026-05 の締めの明細は 2026-04 の訂正の対象にならない（404 BUDGET_027、変更0）
        int correctionsBefore = correctionCount(allocationId);
        correct(allocationId, "2026-04", modify(otherPeriodLine, "1", "1300", 1, "別期間の明細を 2026-04 で訂正"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("BUDGET_027"));
        assertThat(correctionCount(allocationId)).isEqualTo(correctionsBefore);
        assertThat(journals(allocationId, SOURCE_CORRECTION)).hasSize(1);

        // その明細は自分の期間（2026-05）の締めの訂正として通る
        correct(allocationId, "2026-05", modify(otherPeriodLine, "1", monthEnd ? "1500" : "1300", 0,
                "2026-05 の締めの訂正"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.revision").value(1));
        assertThat(recordCount(allocationId, "2026-05")).isEqualTo(1);
    }

    @Test
    @DisplayName("試練43a AC22（改）・AC29 月末締めで 2026-04 を締めた後の 4/30 の勤務は PLANNED にならず、"
            + "未計上の候補に出て、2026-04 への締め後追加（ADD）で計上できる")
    void 試練43a_月末締めで締め後の四月末の勤務は候補から締め後追加で計上できる() throws Exception {
        closingDay(0);
        Long allocationId = allocationBetween("90000", LocalDate.of(2026, 4, 1), LocalDate.of(2026, 6, 30));
        planned(allocationId, workerId, "1200", "4", LocalDate.of(2026, 4, 10));
        closePeriod(APRIL);
        // 締めた後に公開された 4/30 の勤務（α の再公開ガードにより PLANNED は作られない）
        long[] slot = publishedSlot(teamId, LocalDate.of(2026, 4, 30), LocalTime.of(9, 0), LocalTime.of(11, 0),
                workerId);
        hourlyRate(workerId, teamId, "1000", LocalDate.of(2026, 1, 1));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM shift_budget_consumptions WHERE slot_id = ?",
                Integer.class, slot[1])).isZero();

        uncounted(adminId, allocationId, "2026-04")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.slot_id == " + slot[1] + ")].work_date").value("2026-04-30"));

        List<Map<String, Object>> originals = journals(allocationId, SOURCE_MONTHLY);
        correct(allocationId, "2026-04", add(workerId, LocalDate.of(2026, 4, 30), slot[1], slot[0], "2", "1000", 0,
                "締め後に公開された 4/30 の勤務の追加"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.kind").value("ADD"));

        assertThat(recordCount(allocationId, "2026-04")).isEqualTo(1);
        assertThat(journals(allocationId, SOURCE_MONTHLY)).isEqualTo(originals);
        List<Map<String, Object>> deltas = journals(allocationId, SOURCE_CORRECTION);
        assertThat(deltas).hasSize(1);
        assertThat((BigDecimal) deltas.get(0).get("amount")).isEqualByComparingTo("2000");
        assertThat(deltas.get(0).get("transaction_date").toString()).isEqualTo("2026-04-30");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM shift_budget_consumptions WHERE slot_id = ?",
                Integer.class, slot[1])).as("追加は消化行を作らない（budget の訂正履歴に残る）").isZero();
    }

    @Test
    @DisplayName("試練43b AC22（改）・AC24 15日締めで割当 4/1〜4/30 の 4/30 の勤務は 2026-05（4/16〜5/15）の締めで確定し、"
            + "仕訳日は min(締め日, 割当終了日)＝4/30。2026-05 の締めの明細として訂正できる")
    void 試練43b_十五日締めで四月末の勤務は二〇二六年五月の締めの明細として訂正できる() throws Exception {
        closingDay(15);
        Long allocationId = allocationBetween("90000", LocalDate.of(2026, 4, 1), LocalDate.of(2026, 4, 30));
        Long apr10 = planned(allocationId, workerId, "1200", "4", LocalDate.of(2026, 4, 10));
        Long late = planned(allocationId, workerId, "1000", "2", LocalDate.of(2026, 4, 30));
        closePeriod(APRIL);
        closePeriod(MAY);
        assertThat(closeEventOf(apr10)).isEqualTo("2026-04");
        assertThat(closeEventOf(late)).isEqualTo("2026-05");
        List<Map<String, Object>> originalBefore = journals(allocationId, SOURCE_MONTHLY);
        assertThat(originalBefore).extracting(j -> j.get("transaction_date").toString())
                .containsExactlyInAnyOrder("2026-04-15", "2026-04-30");

        correct(allocationId, "2026-05", modify(late, "1", "1000", 0, "4/30 勤務の 2026-05 の締めでの訂正"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.kind").value("MODIFY"));

        assertThat(recordCount(allocationId, "2026-05")).isEqualTo(1);
        assertThat(recordCount(allocationId, "2026-04")).as("2026-04 の締め記録は作られない").isZero();
        assertThat(journals(allocationId, SOURCE_MONTHLY)).isEqualTo(originalBefore);
        List<Map<String, Object>> deltas = journals(allocationId, SOURCE_CORRECTION);
        assertThat(deltas).hasSize(1);
        assertThat((BigDecimal) deltas.get(0).get("amount")).isEqualByComparingTo("-1000");
        assertThat(deltas.get(0).get("transaction_date").toString()).isEqualTo("2026-04-30");
    }

    @Test
    @DisplayName("試練44 AC22 印の無い旧締め（α の移行が取り込んだ LEGACY_IMPORT）が2回ある割当は BUDGET_033（409）で、"
            + "仕訳・訂正・締め記録・消化行の変更は0")
    void 試練44_印の無い旧締めが2回ある割当は期間を特定できず拒否される() throws Exception {
        Long allocationId = allocationBetween("90000", LocalDate.of(2026, 4, 1), LocalDate.of(2026, 6, 30));
        Long aprilLine = consumption(allocationId, nextSlot(), workerId, "1200", "4",
                ShiftBudgetConsumptionStatus.CONFIRMED);
        consumption(allocationId, nextSlot(), workerId, "1300", "4", ShiftBudgetConsumptionStatus.CONFIRMED);
        Long aprilJournal = legacyJournal(allocationId, LocalDate.of(2026, 4, 30), "4800");
        Long mayJournal = legacyJournal(allocationId, LocalDate.of(2026, 5, 31), "5200");
        legacyCloseEvent(allocationId, "2026-04", LocalDate.of(2026, 4, 1), LocalDate.of(2026, 4, 30),
                LocalDate.of(2026, 4, 30), aprilJournal);
        legacyCloseEvent(allocationId, "2026-05", LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 31),
                LocalDate.of(2026, 5, 31), mayJournal);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM shift_budget_consumptions WHERE allocation_id = ? "
                + "AND close_event_id IS NULL", Integer.class, allocationId)).isEqualTo(2);

        List<Map<String, Object>> consumptionsBefore = consumptionRows(allocationId);
        List<Map<String, Object>> originalBefore = journals(allocationId, SOURCE_MONTHLY);
        int journalCountBefore = budgetTransactionCount();

        correct(allocationId, "2026-04", modify(aprilLine, "1.5", "1200", 0, "旧締めの訂正"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("BUDGET_033"));
        correct(allocationId, "2026-05", modify(aprilLine, "1.5", "1200", 0, "旧締めの訂正"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("BUDGET_033"));

        assertThat(recordCount(allocationId, "2026-04")).isZero();
        assertThat(recordCount(allocationId, "2026-05")).isZero();
        assertThat(correctionCount(allocationId)).isZero();
        assertThat(journals(allocationId, SOURCE_CORRECTION)).isEmpty();
        assertThat(journals(allocationId, SOURCE_MONTHLY)).isEqualTo(originalBefore);
        assertThat(budgetTransactionCount()).isEqualTo(journalCountBefore);
        assertThat(consumptionRows(allocationId)).isEqualTo(consumptionsBefore);
    }

    @Test
    @DisplayName("試練67 Codex r5 P2 印の無い旧締めが2回ある割当は、訂正前の履歴でも明細集合を特定できず BUDGET_033（409）。"
            + "close_event_id の無い確定明細を両方の旧締めに数えて元件数を誤らない")
    void 試練67_印の無い旧締めが2回ある割当の履歴は特定できず拒否される() throws Exception {
        Long allocationId = allocationBetween("90000", LocalDate.of(2026, 4, 1), LocalDate.of(2026, 6, 30));
        consumption(allocationId, nextSlot(), workerId, "1200", "4", ShiftBudgetConsumptionStatus.CONFIRMED);
        consumption(allocationId, nextSlot(), workerId, "1300", "4", ShiftBudgetConsumptionStatus.CONFIRMED);
        Long aprilJournal = legacyJournal(allocationId, LocalDate.of(2026, 4, 30), "4800");
        Long mayJournal = legacyJournal(allocationId, LocalDate.of(2026, 5, 31), "5200");
        legacyCloseEvent(allocationId, "2026-04", LocalDate.of(2026, 4, 1), LocalDate.of(2026, 4, 30),
                LocalDate.of(2026, 4, 30), aprilJournal);
        legacyCloseEvent(allocationId, "2026-05", LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 31),
                LocalDate.of(2026, 5, 31), mayJournal);

        for (String periodKey : List.of("2026-04", "2026-05")) {
            mvc.perform(as(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                            .get(base(allocationId, periodKey) + "/corrections"), adminId, orgId))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error.code").value("BUDGET_033"));
        }
        assertThat(recordCount(allocationId, "2026-04")).isZero();
        assertThat(recordCount(allocationId, "2026-05")).isZero();
    }

    @Test
    @DisplayName("試練66 Codex r5 P1 取消済みの締め後追加の勤務枠で、再公開の予定記録と取消の取消（復活）が並行しても"
            + "デッドロックしない（両経路とも勤務枠 → 訂正行の順にロックする）。復活が成功し、予定は作られない")
    void 試練66_再公開と復活の並行でデッドロックしない() throws Exception {
        closingDay(0);
        Long allocationId = allocationBetween("90000", LocalDate.of(2026, 4, 1), LocalDate.of(2026, 5, 31));
        planned(allocationId, workerId, "1200", "4", LocalDate.of(2026, 4, 10));
        closePeriod(APRIL);
        long[] slot = publishedSlot(teamId, LocalDate.of(2026, 4, 25), LocalTime.of(9, 0), LocalTime.of(11, 0),
                workerId);
        hourlyRate(workerId, teamId, "1000", LocalDate.of(2026, 1, 1));
        String added = data(correct(allocationId, "2026-04", add(workerId, LocalDate.of(2026, 4, 25), slot[1],
                slot[0], "2", "1000", 0, "4月の追加")).andExpect(status().isCreated())).path("added_line_id").asText();
        String cancel = data(correct(allocationId, "2026-04", cancelAdded(added, 1, "4月の追加を取消"))
                .andExpect(status().isCreated())).path("id").asText();
        // 勤務枠が未締めの 5月へ移る（再公開を待つ）
        jdbc.update("UPDATE shift_slots SET slot_date = ? WHERE id = ?", LocalDate.of(2026, 5, 12), slot[1]);
        long generation = jdbc.queryForObject("SELECT publication_generation FROM shift_schedules WHERE id = ?",
                Long.class, slot[0]);
        int failedBefore = jdbc.queryForObject("SELECT COUNT(*) FROM shift_budget_failed_events", Integer.class);

        CompletableFuture<Void> republish;
        CompletableFuture<Integer> revival;
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            // 勤務枠の訂正行（追加・取消）を別接続で握る。先に送る復活は訂正行の手前で、後から走る再公開は
            // 勤務枠を取った後の訂正行の共有ロックで待つ。訂正行を先に取る実装（訂正行 → 勤務枠）だと、解放後に
            // 復活が訂正行を取って勤務枠を待ち、再公開が勤務枠を持ったまま訂正行を待つ循環になる
            try (PreparedStatement ps = holder.prepareStatement(
                    "SELECT id FROM budget_monthly_close_corrections WHERE slot_id = ? FOR UPDATE")) {
                ps.setLong(1, slot[1]);
                ps.executeQuery().close();
            }
            revival = CompletableFuture.supplyAsync(() -> revive(allocationId, "2026-04", cancel));
            Thread.sleep(2000);
            republish = CompletableFuture.runAsync(() -> recordListener.onShiftPublished(
                    new ShiftPublishedEvent(slot[0], teamId, adminId, null, generation)));
            Thread.sleep(2000);
            assertThat(republish.isDone() || revival.isDone()).as("両者ともロックを待つはず").isFalse();
            holder.commit();
        }
        republish.get(60, TimeUnit.SECONDS);
        assertThat(revival.get(60, TimeUnit.SECONDS)).as("復活はデッドロックで落ちずに成功する").isEqualTo(201);
        List<Map<String, Object>> failed = jdbc.queryForList("SELECT event_type, source_id, error_message "
                + "FROM shift_budget_failed_events ORDER BY id");
        assertThat(failed.size() - failedBefore).as("再公開の予定記録もデッドロックで失敗しない: %s", failed).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM shift_budget_consumptions WHERE slot_id = ? "
                + "AND user_id = ? AND status IN ('PLANNED', 'CONFIRMED') AND deleted_at IS NULL", Integer.class,
                slot[1], workerId)).as("復活した締め後追加で計上済みなので予定は作らない").isZero();
    }

    @Test
    @DisplayName("試練71 Codex r7 P1 印の無い旧締めが2回ある割当は、金額が偶然一致しても（4月 4,800円・5月 0円）明細を特定せず、"
            + "登録・履歴とも BUDGET_033（409）")
    void 試練71_旧締めが複数あれば金額が一致しても特定しない() throws Exception {
        Long allocationId = allocationBetween("90000", LocalDate.of(2026, 4, 1), LocalDate.of(2026, 6, 30));
        Long aprilLine = consumption(allocationId, nextSlot(), workerId, "1200", "4",
                ShiftBudgetConsumptionStatus.CONFIRMED);
        Long aprilJournal = legacyJournal(allocationId, LocalDate.of(2026, 4, 30), "4800");
        Long mayJournal = legacyJournal(allocationId, LocalDate.of(2026, 5, 31), "0");
        legacyCloseEvent(allocationId, "2026-04", LocalDate.of(2026, 4, 1), LocalDate.of(2026, 4, 30),
                LocalDate.of(2026, 4, 30), aprilJournal);
        legacyCloseEvent(allocationId, "2026-05", LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 31),
                LocalDate.of(2026, 5, 31), mayJournal);
        List<Map<String, Object>> consumptionsBefore = consumptionRows(allocationId);

        correct(allocationId, "2026-04", modify(aprilLine, "1.5", "1200", 0, "旧締めの訂正"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("BUDGET_033"));
        for (String periodKey : List.of("2026-04", "2026-05")) {
            mvc.perform(as(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                            .get(base(allocationId, periodKey) + "/corrections"), adminId, orgId))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error.code").value("BUDGET_033"));
        }
        assertThat(recordCount(allocationId, "2026-04")).isZero();
        assertThat(correctionCount(allocationId)).isZero();
        assertThat(journals(allocationId, SOURCE_CORRECTION)).isEmpty();
        assertThat(consumptionRows(allocationId)).isEqualTo(consumptionsBefore);
    }

    @Test
    @DisplayName("試練72 Codex r7 P1 締め済みの原明細を CANCEL した勤務枠を未締めの 5月へ移して再公開すると、5月に予定を記録し、"
            + "5月を締めると元の 4月の確定明細と並んで確定する（一意制約に当たらない）。移動先の締め後は未計上一覧にも出ない")
    void 試練72_取消した原明細の勤務枠は移動先で計上し直せる() throws Exception {
        closingDay(0);
        Long allocationId = allocationBetween("90000", LocalDate.of(2026, 4, 1), LocalDate.of(2026, 5, 31));
        hourlyRate(workerId, teamId, "1000", LocalDate.of(2026, 1, 1));
        Long line = planned(allocationId, workerId, "1000", "8", LocalDate.of(2026, 4, 25));
        long slotId = jdbc.queryForObject("SELECT slot_id FROM shift_budget_consumptions WHERE id = ?", Long.class, line);
        long scheduleId = jdbc.queryForObject("SELECT schedule_id FROM shift_slots WHERE id = ?", Long.class, slotId);
        closePeriod(APRIL);
        correct(allocationId, "2026-04", cancel(line, 0, "4月の勤務を取消（実は5月の勤務）"))
                .andExpect(status().isCreated());

        // 勤務枠が未締めの 5月へ移り、再公開される
        jdbc.update("UPDATE shift_slots SET slot_date = ? WHERE id = ?", LocalDate.of(2026, 5, 12), slotId);
        long generation = jdbc.queryForObject("SELECT publication_generation FROM shift_schedules WHERE id = ?",
                Long.class, scheduleId);
        int failedBefore = jdbc.queryForObject("SELECT COUNT(*) FROM shift_budget_failed_events", Integer.class);
        recordListener.onShiftPublished(new ShiftPublishedEvent(scheduleId, teamId, adminId, null, generation));

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM shift_budget_failed_events", Integer.class))
                .isEqualTo(failedBefore);
        assertThat(jdbc.queryForList("SELECT CAST(work_date AS CHAR) FROM shift_budget_consumptions WHERE slot_id = ? "
                + "AND user_id = ? AND status = 'PLANNED' AND deleted_at IS NULL", String.class, slotId, workerId))
                .as("取り消した原明細の勤務は移動先の 5月で予定として記録される").containsExactly("2026-05-12");

        closePeriod(MAY);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM shift_budget_consumptions WHERE slot_id = ? AND user_id = ? "
                + "AND status = 'CONFIRMED' AND deleted_at IS NULL", Integer.class, slotId, workerId))
                .as("4月の原明細（取消済み）と 5月の確定明細が並ぶ").isEqualTo(2);
        assertThat(slotUsers(uncounted(adminId, allocationId, "2026-05"))).doesNotContain(slotId + ":" + workerId);
        // 4月の締めの明細・履歴は変わらない（原明細は書き換えない）
        mvc.perform(as(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get(base(allocationId, "2026-04") + "/corrections"), adminId, orgId))
                .andExpect(status().isOk());
    }

    // ───────────── Codex 検分（β）P1-1・P1-3 の回帰 ─────────────

    @Test
    @DisplayName("試練48 20日締めの組織では、ADD の勤務日を暦月ではなく締め期間（2026-05＝4/21〜5/20）と割当期間の共通範囲で検証する。"
            + "一覧に出た 4/25 の勤務は 2026-05 へ追加でき、範囲外の 5/25 の勤務は 400 で変更0")
    void 試練48_ADDの勤務日は締め期間で検証する() throws Exception {
        closingDay(20);
        Long allocationId = allocationBetween("90000", LocalDate.of(2026, 4, 1), LocalDate.of(2026, 5, 31));
        planned(allocationId, workerId, "1200", "4", LocalDate.of(2026, 4, 10));
        closePeriod(APRIL);
        closePeriod(MAY);
        // 締めた後に公開された勤務（PLANNED は作られない）
        long[] apr25 = publishedSlot(teamId, LocalDate.of(2026, 4, 25), LocalTime.of(9, 0), LocalTime.of(11, 0),
                workerId);
        long[] may25 = publishedSlot(teamId, LocalDate.of(2026, 5, 25), LocalTime.of(9, 0), LocalTime.of(11, 0),
                workerId);
        hourlyRate(workerId, teamId, "1000", LocalDate.of(2026, 1, 1));
        uncounted(adminId, allocationId, "2026-05")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.slot_id == " + apr25[1] + ")].work_date").value("2026-04-25"));
        int journalsBefore = journals(allocationId, SOURCE_CORRECTION).size();

        // 締め期間（4/21〜5/20）の外の勤務は、暦月が 5月でも 2026-05 の締めへは追加できない
        correct(allocationId, "2026-05", add(workerId, LocalDate.of(2026, 5, 25), may25[1], may25[0], "2", "1000", 0,
                "締め期間外の勤務")).andExpect(status().isBadRequest());
        assertThat(correctionCount(allocationId)).isZero();
        assertThat(journals(allocationId, SOURCE_CORRECTION)).hasSize(journalsBefore);

        // 一覧に出た 4/25 の勤務は、暦月が 4月でも 2026-05 の締めへ追加できる
        correct(allocationId, "2026-05", add(workerId, LocalDate.of(2026, 4, 25), apr25[1], apr25[0], "2", "1000", 0,
                "一覧から 4/25 の勤務を追加")).andExpect(status().isCreated());
        assertThat(recordCount(allocationId, "2026-05")).isEqualTo(1);
    }

    @Test
    @DisplayName("試練49 追加済みの勤務枠の日付が別の締め期間へ移っても、同じ枠×人を移動先の締めの未計上候補に出さず、"
            + "移動先への ADD・取消済み追加の復活による二重計上は 409")
    void 試練49_締め期間をまたぐ二重計上を拒否する() throws Exception {
        closingDay(0);
        Long allocationId = allocationBetween("90000", LocalDate.of(2026, 4, 1), LocalDate.of(2026, 5, 31));
        planned(allocationId, workerId, "1200", "4", LocalDate.of(2026, 4, 10));
        planned(allocationId, workerId, "1300", "4", LocalDate.of(2026, 5, 10));
        closePeriod(APRIL);
        closePeriod(MAY);
        long[] slot = publishedSlot(teamId, LocalDate.of(2026, 4, 25), LocalTime.of(9, 0), LocalTime.of(11, 0),
                workerId);
        hourlyRate(workerId, teamId, "1000", LocalDate.of(2026, 1, 1));
        String aprilAdd = data(correct(allocationId, "2026-04", add(workerId, LocalDate.of(2026, 4, 25), slot[1],
                slot[0], "2", "1000", 0, "4/25 の勤務の追加")).andExpect(status().isCreated())).path("added_line_id").asText();

        // 勤務枠が 5月へ移動（再公開）
        jdbc.update("UPDATE shift_slots SET slot_date = ? WHERE id = ?", LocalDate.of(2026, 5, 12), slot[1]);
        uncounted(adminId, allocationId, "2026-05")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.slot_id == " + slot[1] + ")]").isEmpty());
        correct(allocationId, "2026-05", add(workerId, LocalDate.of(2026, 5, 12), slot[1], slot[0], "2", "1000", 0,
                "同じ勤務の二重追加")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("BUDGET_030"));
        assertThat(recordCount(allocationId, "2026-05")).as("拒否された追加は締め記録を残さない").isZero();

        // 4月の追加を取り消してから 5月へ追加し直すのはよいが、4月の取消を取り消して復活させると二重計上になる
        String cancelId = data(correct(allocationId, "2026-04", cancelAdded(aprilAdd, 1, "5月の勤務として計上し直す"))
                .andExpect(status().isCreated())).path("id").asText();
        correct(allocationId, "2026-05", add(workerId, LocalDate.of(2026, 5, 12), slot[1], slot[0], "2", "1000", 0,
                "5月の勤務として追加")).andExpect(status().isCreated());
        int before = correctionCount(allocationId);
        postReversal(adminId, orgId, allocationId, "2026-04", cancelId, reversal(2, "取消の取消"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("BUDGET_030"));
        assertThat(correctionCount(allocationId)).isEqualTo(before);
    }

    @Test
    @DisplayName("試練55 Codex r2 P1-2 締め後に追加（ADD）した勤務枠が未締めの期間へ移って再公開されても、同じ枠×人の予定（PLANNED）を作らず二重計上しない")
    void 試練55_締め後追加済みの枠は移動先の未締め期間で予定にしない() throws Exception {
        closingDay(0);
        Long allocationId = allocationBetween("90000", LocalDate.of(2026, 4, 1), LocalDate.of(2026, 5, 31));
        planned(allocationId, workerId, "1200", "4", LocalDate.of(2026, 4, 10));
        closePeriod(APRIL);
        long[] slot = publishedSlot(teamId, LocalDate.of(2026, 4, 25), LocalTime.of(9, 0), LocalTime.of(11, 0),
                workerId);
        hourlyRate(workerId, teamId, "1000", LocalDate.of(2026, 1, 1));
        correct(allocationId, "2026-04", add(workerId, LocalDate.of(2026, 4, 25), slot[1], slot[0], "2", "1000", 0,
                "4/25 の勤務の追加")).andExpect(status().isCreated());
        BigDecimal consumedBefore = new BigDecimal(String.valueOf(allocationCache(allocationId).get("consumed_amount")));

        // 勤務枠が未締めの 5月へ移動し、再公開される
        jdbc.update("UPDATE shift_slots SET slot_date = ? WHERE id = ?", LocalDate.of(2026, 5, 12), slot[1]);
        long generation = jdbc.queryForObject("SELECT publication_generation FROM shift_schedules WHERE id = ?",
                Long.class, slot[0]);
        recordListener.onShiftPublished(new ShiftPublishedEvent(slot[0], teamId, adminId, null, generation));

        Integer live = jdbc.queryForObject("SELECT COUNT(*) FROM shift_budget_consumptions WHERE slot_id = ? "
                + "AND user_id = ? AND status IN ('PLANNED', 'CONFIRMED') AND deleted_at IS NULL", Integer.class,
                slot[1], workerId);
        assertThat(live).as("締め後追加で計上済みの枠×人を予定として二重に計上しない").isZero();
        assertThat(new BigDecimal(String.valueOf(allocationCache(allocationId).get("consumed_amount"))))
                .as("消化額を増やさない").isEqualByComparingTo(consumedBefore);
    }

    @Test
    @DisplayName("試練56 Codex r2 P1-3 同じ年度の別の締め期間で、同じ勤務枠×人の取消済み追加を同時に復活させても、片方だけ成功し他方は 409（年度行ロック後の重複検査は最新のコミット済みを読む）")
    void 試練56_別の締め期間での同時復活は片方だけ() throws Exception {
        closingDay(0);
        Long allocationId = allocationBetween("90000", LocalDate.of(2026, 4, 1), LocalDate.of(2026, 5, 31));
        planned(allocationId, workerId, "1200", "4", LocalDate.of(2026, 4, 10));
        planned(allocationId, workerId, "1300", "4", LocalDate.of(2026, 5, 10));
        closePeriod(APRIL);
        closePeriod(MAY);
        long[] slot = publishedSlot(teamId, LocalDate.of(2026, 4, 25), LocalTime.of(9, 0), LocalTime.of(11, 0),
                workerId);
        hourlyRate(workerId, teamId, "1000", LocalDate.of(2026, 1, 1));
        String aprilAdd = data(correct(allocationId, "2026-04", add(workerId, LocalDate.of(2026, 4, 25), slot[1],
                slot[0], "2", "1000", 0, "4月の追加")).andExpect(status().isCreated())).path("added_line_id").asText();
        String aprilCancel = data(correct(allocationId, "2026-04", cancelAdded(aprilAdd, 1, "4月の追加を取消"))
                .andExpect(status().isCreated())).path("id").asText();
        jdbc.update("UPDATE shift_slots SET slot_date = ? WHERE id = ?", LocalDate.of(2026, 5, 12), slot[1]);
        String mayAdd = data(correct(allocationId, "2026-05", add(workerId, LocalDate.of(2026, 5, 12), slot[1],
                slot[0], "2", "1000", 0, "5月の追加")).andExpect(status().isCreated())).path("added_line_id").asText();
        String mayCancel = data(correct(allocationId, "2026-05", cancelAdded(mayAdd, 1, "5月の追加を取消"))
                .andExpect(status().isCreated())).path("id").asText();

        CompletableFuture<Integer> april;
        CompletableFuture<Integer> may;
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            try (PreparedStatement ps = holder.prepareStatement(
                    "SELECT id FROM budget_fiscal_years WHERE id = ? FOR UPDATE")) {
                ps.setLong(1, fiscalYearId);
                ps.executeQuery().close();
            }
            april = CompletableFuture.supplyAsync(() -> revive(allocationId, "2026-04", aprilCancel));
            may = CompletableFuture.supplyAsync(() -> revive(allocationId, "2026-05", mayCancel));
            Thread.sleep(2000);
            assertThat(april.isDone() || may.isDone()).as("両者とも年度行ロックを待つはず").isFalse();
            holder.commit();
        }
        List<Integer> statuses = new java.util.ArrayList<>(List.of(april.get(60, TimeUnit.SECONDS),
                may.get(60, TimeUnit.SECONDS)));
        java.util.Collections.sort(statuses);
        assertThat(statuses).as("同じ枠×人を2つの締めで同時に復活させない").containsExactly(201, 409);
        Integer liveAdded = jdbc.queryForObject("SELECT COUNT(*) FROM budget_monthly_close_corrections c "
                + "JOIN budget_monthly_close_records r ON r.id = c.close_record_id "
                + "WHERE r.allocation_id = ? AND c.line_kind = 'ADDED' AND c.slot_id = ? AND c.revision = ("
                + "SELECT MAX(c2.revision) FROM budget_monthly_close_corrections c2 "
                + "WHERE c2.close_record_id = c.close_record_id AND c2.added_line_id = c.added_line_id) "
                + "AND c.after_line_status = 'CONFIRMED'", Integer.class, allocationId, slot[1]);
        assertThat(liveAdded).as("生存する追加明細は1件だけ").isEqualTo(1);
    }

    @Test
    @DisplayName("試練57 Codex r3 P1-B 4月の割当で締め後に追加（ADD）した勤務枠が、5月の別の割当の期間へ移って締められても、"
            + "5月の未計上一覧に出さず、5月の割当への ADD も 409 BUDGET_030（重複検査・候補の除外は割当をまたいで勤務枠×人で見る）")
    void 試練57_割当をまたぐ締め後追加の二重計上を防ぐ() throws Exception {
        closingDay(0);
        Long april = allocationBetween("90000", LocalDate.of(2026, 4, 1), LocalDate.of(2026, 4, 30));
        Long may = allocationBetween("90000", LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 31));
        planned(april, workerId, "1200", "4", LocalDate.of(2026, 4, 10));
        planned(may, workerId, "1300", "4", LocalDate.of(2026, 5, 10));
        closePeriod(APRIL);
        long[] slot = publishedSlot(teamId, LocalDate.of(2026, 4, 25), LocalTime.of(9, 0), LocalTime.of(11, 0),
                workerId);
        hourlyRate(workerId, teamId, "1000", LocalDate.of(2026, 1, 1));
        correct(april, "2026-04", add(workerId, LocalDate.of(2026, 4, 25), slot[1], slot[0], "2", "1000", 0,
                "4/25 の勤務の追加")).andExpect(status().isCreated());

        // 勤務枠が 5月（別の割当の期間）へ移り、5月が締められる
        jdbc.update("UPDATE shift_slots SET slot_date = ? WHERE id = ?", LocalDate.of(2026, 5, 12), slot[1]);
        closePeriod(MAY);

        com.fasterxml.jackson.databind.JsonNode items = data(uncounted(adminId, may, "2026-05")
                .andExpect(status().isOk())).path("items");
        for (com.fasterxml.jackson.databind.JsonNode item : items) {
            assertThat(item.path("slot_id").asLong() == slot[1] && item.path("user_id").asLong() == workerId)
                    .as("4月の割当で追加済みの枠×人を5月の未計上一覧に出さない: %s", item).isFalse();
        }
        int before = correctionCount(may);
        correct(may, "2026-05", add(workerId, LocalDate.of(2026, 5, 12), slot[1], slot[0], "2", "1000", 0,
                "5月の割当への追加")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("BUDGET_030"));
        assertThat(correctionCount(may)).as("5月の割当に訂正を作らない").isEqualTo(before);
    }

    @Test
    @DisplayName("試練58 Codex r3 P1-C 取消済みの締め後追加の勤務枠が未締めの期間へ移ったあと、再公開の予定記録と取消の取消が同時に走っても、"
            + "勤務枠×人を計上するのは片方だけ（両経路が勤務枠の行ロックで直列化され、後の側は先の計上を最新のコミット済みで読む）")
    void 試練58_再公開の予定記録と取消の取消の並行は片方だけ計上する() throws Exception {
        closingDay(0);
        Long allocationId = allocationBetween("90000", LocalDate.of(2026, 4, 1), LocalDate.of(2026, 5, 31));
        planned(allocationId, workerId, "1200", "4", LocalDate.of(2026, 4, 10));
        closePeriod(APRIL);
        long[] slot = publishedSlot(teamId, LocalDate.of(2026, 4, 25), LocalTime.of(9, 0), LocalTime.of(11, 0),
                workerId);
        hourlyRate(workerId, teamId, "1000", LocalDate.of(2026, 1, 1));
        String added = data(correct(allocationId, "2026-04", add(workerId, LocalDate.of(2026, 4, 25), slot[1],
                slot[0], "2", "1000", 0, "4月の追加")).andExpect(status().isCreated())).path("added_line_id").asText();
        String cancel = data(correct(allocationId, "2026-04", cancelAdded(added, 1, "4月の追加を取消"))
                .andExpect(status().isCreated())).path("id").asText();
        // 勤務枠が未締めの 5月へ移る（再公開を待つ）
        jdbc.update("UPDATE shift_slots SET slot_date = ? WHERE id = ?", LocalDate.of(2026, 5, 12), slot[1]);
        long generation = jdbc.queryForObject("SELECT publication_generation FROM shift_schedules WHERE id = ?",
                Long.class, slot[0]);

        CompletableFuture<Void> republish;
        CompletableFuture<Integer> revival;
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            // 公開側は親のスケジュール行、訂正側は年度行で待たせ、両者が自分の検査を済ませた状態で同時に放つ
            try (PreparedStatement ps = holder.prepareStatement(
                    "SELECT id FROM shift_schedules WHERE id = ? FOR UPDATE")) {
                ps.setLong(1, slot[0]);
                ps.executeQuery().close();
            }
            try (PreparedStatement ps = holder.prepareStatement(
                    "SELECT id FROM budget_fiscal_years WHERE id = ? FOR UPDATE")) {
                ps.setLong(1, fiscalYearId);
                ps.executeQuery().close();
            }
            republish = CompletableFuture.runAsync(() -> recordListener.onShiftPublished(
                    new ShiftPublishedEvent(slot[0], teamId, adminId, null, generation)));
            revival = CompletableFuture.supplyAsync(() -> revive(allocationId, "2026-04", cancel));
            Thread.sleep(2000);
            assertThat(republish.isDone() || revival.isDone()).as("両者ともロックを待つはず").isFalse();
            holder.commit();
        }
        republish.get(60, TimeUnit.SECONDS);
        int revived = revival.get(60, TimeUnit.SECONDS);
        Integer planned = jdbc.queryForObject("SELECT COUNT(*) FROM shift_budget_consumptions WHERE slot_id = ? "
                + "AND user_id = ? AND status IN ('PLANNED', 'CONFIRMED') AND deleted_at IS NULL", Integer.class,
                slot[1], workerId);
        assertThat(revived).as("取消の取消は成功か 409").isIn(201, 409);
        assertThat((revived == 201 ? 1 : 0) + planned)
                .as("同じ勤務枠×人を予定と締め後追加の両方で計上しない（復活=%s, 予定=%s）", revived, planned)
                .isEqualTo(1);
    }

    @Test
    @DisplayName("試練59 Codex r3 P2-D 組織全体の割当では、勤務日ごとの計上先の規則（その日にチーム個別の割当があればそちら）で、"
            + "未計上一覧と ADD の対象を同じに判定する（一覧に出た勤務は ADD でき、チーム個別の割当の日の勤務は一覧にも出ず ADD は 404）")
    void 試練59_組織全体の割当の未計上一覧とADDの対象は同じ規則() throws Exception {
        closingDay(0);
        Long orgWide = allocation(orgId, null, fiscalYearId, categoryId, "90000");
        jdbc.update("UPDATE shift_budget_allocations SET period_start = ?, period_end = ? WHERE id = ?",
                LocalDate.of(2026, 4, 1), LocalDate.of(2026, 5, 31), orgWide);
        Long team2 = tx.execute(s -> {
            Long t = insertTeam();
            insertTeamOrgMembership(t, orgId);
            em.flush();
            return t;
        });
        // チーム2は 5月だけチーム個別の割当を持つ（4月の勤務は組織全体の割当、5月の勤務はチーム個別の割当へ計上される）
        Long team2May = allocation(orgId, team2, fiscalYearId, categoryId, "90000");
        jdbc.update("UPDATE shift_budget_allocations SET period_start = ?, period_end = ? WHERE id = ?",
                LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 31), team2May);
        planned(orgWide, workerId, "1200", "4", LocalDate.of(2026, 4, 10));
        planned(orgWide, workerId, "1200", "4", LocalDate.of(2026, 5, 10));
        closePeriod(APRIL);
        closePeriod(MAY);
        long[] aprilSlot = publishedSlot(team2, LocalDate.of(2026, 4, 20), LocalTime.of(9, 0), LocalTime.of(11, 0),
                workerId);
        long[] maySlot = publishedSlot(team2, LocalDate.of(2026, 5, 20), LocalTime.of(9, 0), LocalTime.of(11, 0),
                workerId);
        hourlyRate(workerId, team2, "1000", LocalDate.of(2026, 1, 1));

        assertThat(slotUsers(uncounted(adminId, orgWide, "2026-04")))
                .as("その日にチーム個別の割当が無いチーム2の4月の勤務は、組織全体の割当の未計上").contains(aprilSlot[1] + ":" + workerId);
        correct(orgWide, "2026-04", add(workerId, LocalDate.of(2026, 4, 20), aprilSlot[1], aprilSlot[0], "2", "1000", 0,
                "一覧に出た勤務の追加")).andExpect(status().isCreated());

        assertThat(slotUsers(uncounted(adminId, orgWide, "2026-05")))
                .as("チーム個別の割当がある日の勤務は、組織全体の割当の未計上に出さない").doesNotContain(maySlot[1] + ":" + workerId);
        correct(orgWide, "2026-05", add(workerId, LocalDate.of(2026, 5, 20), maySlot[1], maySlot[0], "2", "1000", 0,
                "チーム個別の割当の日の勤務")).andExpect(status().isNotFound());
    }

    private List<String> slotUsers(org.springframework.test.web.servlet.ResultActions result) throws Exception {
        List<String> keys = new java.util.ArrayList<>();
        for (com.fasterxml.jackson.databind.JsonNode item : data(result.andExpect(status().isOk())).path("items")) {
            keys.add(item.path("slot_id").asLong() + ":" + item.path("user_id").asLong());
        }
        return keys;
    }

    private int revive(Long allocationId, String periodKey, String cancelId) {
        try {
            return postReversal(adminId, orgId, allocationId, periodKey, cancelId, reversal(2, "取消の取消"))
                    .andReturn().getResponse().getStatus();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("試練77 Codex r9 P1 導入前に汎用取消（反転仕訳）された旧締めは、明細の合計が原仕訳と一致しても訂正・履歴・未計上一覧とも"
            + " BUDGET_033（409）で拒否し、差額仕訳を作らない")
    void 試練77_汎用取消された旧締めは訂正しない() throws Exception {
        Long allocationId = allocationBetween("90000", LocalDate.of(2026, 4, 1), LocalDate.of(2026, 4, 30));
        Long aprilLine = consumption(allocationId, nextSlot(), workerId, "1200", "4",
                ShiftBudgetConsumptionStatus.CONFIRMED);
        Long aprilJournal = legacyJournal(allocationId, LocalDate.of(2026, 4, 30), "4800");
        legacyCloseEvent(allocationId, "2026-04", LocalDate.of(2026, 4, 1), LocalDate.of(2026, 4, 30),
                LocalDate.of(2026, 4, 30), aprilJournal);
        // 汎用取消の禁止（BUDGET_023）より前に BudgetTransactionService.reverse が作った反転仕訳（収支は 0 になっている）
        tx.executeWithoutResult(s -> {
            BudgetTransactionEntity reversal = BudgetTransactionEntity.builder().fiscalYearId(fiscalYearId)
                    .categoryId(categoryId).scopeType("TEAM").scopeId(teamId)
                    .transactionType(BudgetTransactionType.INCOME).amount(new BigDecimal("4800"))
                    .transactionDate(LocalDate.of(2026, 5, 2)).title("[取消] 2026年4月 シフト人件費（自動集計） - 誤計上")
                    .approvalStatus(BudgetApprovalStatus.APPROVED).reversalOfId(aprilJournal).recordedBy(adminId).build();
            em.persist(reversal);
            em.flush();
        });
        int transactionsBefore = budgetTransactionCount();

        correct(allocationId, "2026-04", modify(aprilLine, "1.5", "1200", 0, "反転済みの旧締めの訂正"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("BUDGET_033"));
        mvc.perform(as(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get(base(allocationId, "2026-04") + "/corrections"), adminId, orgId))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("BUDGET_033"));
        uncounted(adminId, allocationId, "2026-04")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("BUDGET_033"));
        assertThat(recordCount(allocationId, "2026-04")).isZero();
        assertThat(correctionCount(allocationId)).isZero();
        assertThat(journals(allocationId, SOURCE_CORRECTION)).isEmpty();
        assertThat(budgetTransactionCount()).isEqualTo(transactionsBefore);
    }

    /** 締めイベント導入前の締めの原月次仕訳（印の無い旧締め）を作り、仕訳 ID を返す。 */
    private Long legacyJournal(Long allocationId, LocalDate date, String amount) {
        return tx.execute(s -> {
            BudgetTransactionEntity journal = BudgetTransactionEntity.builder().fiscalYearId(fiscalYearId)
                    .categoryId(categoryId).scopeType("TEAM").scopeId(teamId)
                    .transactionType(BudgetTransactionType.EXPENSE).amount(new BigDecimal(amount)).transactionDate(date)
                    .title(date.getYear() + "年" + date.getMonthValue() + "月 シフト人件費（自動集計）")
                    .isAutoRecorded(true).sourceType(SOURCE_MONTHLY).sourceId(allocationId)
                    .approvalStatus(BudgetApprovalStatus.APPROVED).recordedBy(adminId).build();
            em.persist(journal);
            em.flush();
            return journal.getId();
        });
    }
}
