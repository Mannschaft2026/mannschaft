package com.mannschaft.app.shiftbudget.closecorrection;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-260909-2152 AC10（検分指摘1）: 同じ command_id の同時送信は両方とも同じ結果（履歴1・仕訳1）になる。
 *
 * <p>年度行を別接続で握って 2 リクエストを同時に待たせ、両者が最初の command 検索（スナップショット確定）を
 * 済ませた状態から解放する。後発が年度行ロック待ちの後の再検索で、先発のコミット済み行を読めなければ
 * revision 不一致で 409 になる（REPEATABLE READ の落とし穴）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-260909-2152 同 command 同時送信（実DB・実HTTP）")
class MonthlyCloseCorrectionConcurrentCommandIT extends MonthlyCloseCorrectionTestBase {

    @Autowired private DataSource dataSource;

    @Test
    @DisplayName("試練47 AC10 同じ command_id を同時に2回送っても両方 201 で、履歴1件・差額仕訳1件")
    void 試練47_同command同時送信は両方同結果() throws Exception {
        Long allocationId = allocation("50000");
        planned(allocationId, workerId, "1200", "4");
        planned(allocationId, workerId, "1300", "4");
        closeJune();
        Long lineA = consumptionIdOf(allocationId, "1200");
        Map<String, Object> body = modify(lineA, "1.5", "1200", 0, "同時送信");

        CompletableFuture<Integer> first;
        CompletableFuture<Integer> second;
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            try (PreparedStatement ps = holder.prepareStatement(
                    "SELECT id FROM budget_fiscal_years WHERE id = ? FOR UPDATE")) {
                ps.setLong(1, fiscalYearId);
                ps.executeQuery().close();
            }
            first = CompletableFuture.supplyAsync(() -> send(allocationId, body));
            second = CompletableFuture.supplyAsync(() -> send(allocationId, body));
            Thread.sleep(2000);
            assertThat(first.isDone() || second.isDone()).as("両者とも年度行ロックを待つはず").isFalse();
            holder.commit();
        }
        assertThat(first.get(60, TimeUnit.SECONDS)).isEqualTo(201);
        assertThat(second.get(60, TimeUnit.SECONDS)).isEqualTo(201);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM budget_monthly_close_corrections WHERE command_id = UNHEX(REPLACE(?, '-', ''))",
                Integer.class, (String) body.get("command_id")))
                .isEqualTo(1);
        assertThat(journals(allocationId, SOURCE_CORRECTION)).hasSize(1);
    }

    // ───────────── 試練62（Codex r4 P1）訂正の書込み TX の読み取りはすべてロック付き ─────────────
    // 年度行を別接続で握り、先に MODIFY（4800→6000、expected 0）、少し遅れて同じ明細の CANCEL（expected 1）を送る。
    // CANCEL の TX は最初の通常 SELECT でスナップショットを確定してから年度行を待つ。明細の最新の訂正を通常 SELECT で
    // 読むと、先行の MODIFY（revision 1）が見えず、元の 4800 を基準に取消して月合計が 11200−4800=6400 にずれる。
    // ロック付き読み取りなら 6000 を基準に取消し、月合計は 5200（明細の合計）になる。

    @Test
    @DisplayName("試練62 同じ明細への MODIFY と直後の CANCEL が同時に走っても、取消は先行の訂正後を基準にし、月合計が明細の合計と一致する")
    void 試練62_同一明細のMODIFYとCANCELの同時実行で合計が整合() throws Exception {
        Long allocationId = allocation("50000");
        planned(allocationId, workerId, "1200", "4");
        planned(allocationId, workerId, "1300", "4");
        closeJune();
        Long lineA = consumptionIdOf(allocationId, "1200");
        Map<String, Object> modifyBody = modify(lineA, "5", "1200", 0, "先行の訂正");
        Map<String, Object> cancelBody = cancel(lineA, 1, "直後の取消");

        CompletableFuture<Integer> first;
        CompletableFuture<Integer> second;
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            lockFiscalYear(holder);
            first = CompletableFuture.supplyAsync(() -> send(allocationId, modifyBody));
            // MODIFY が先に年度行を待ち始めてから CANCEL を送る（InnoDB はロック待ちを到着順に渡す）
            Thread.sleep(1500);
            second = CompletableFuture.supplyAsync(() -> send(allocationId, cancelBody));
            Thread.sleep(1500);
            assertThat(first.isDone() || second.isDone()).as("両者とも年度行ロックを待つはず").isFalse();
            holder.commit();
        }
        assertThat(first.get(60, TimeUnit.SECONDS)).isEqualTo(201);
        assertThat(second.get(60, TimeUnit.SECONDS)).as("先行の訂正の直後の取消（expected_revision=1）は成功する").isEqualTo(201);

        BigDecimal cancelledFrom = jdbc.queryForObject("SELECT before_amount FROM budget_monthly_close_corrections "
                        + "WHERE command_id = UNHEX(REPLACE(?, '-', ''))", BigDecimal.class,
                (String) cancelBody.get("command_id"));
        assertThat(cancelledFrom).as("取消は先行の訂正後（6000）を基準にする").isEqualByComparingTo("6000");
        Map<String, Object> rec = jdbc.queryForMap("SELECT revision, posted_total, exact_total "
                + "FROM budget_monthly_close_records WHERE allocation_id = ?", allocationId);
        assertThat(((Number) rec.get("revision")).longValue()).isEqualTo(2L);
        assertThat((BigDecimal) rec.get("exact_total")).as("月合計＝明細の合計（5200）").isEqualByComparingTo("5200");
        assertThat((BigDecimal) rec.get("posted_total")).isEqualByComparingTo("5200");
        assertAllocationAmounts(adminId, allocationId, "5200", "5200", "-4800");
    }

    // ───────────── 試練63（Codex r4 P2）新規 ADD は勤務枠のロック後に勤務日・削除状態を再検証 ─────────────

    @Test
    @DisplayName("試練63 ADD の事前検証の後、勤務枠のロックまでに枠が別の日付へ移動したら、古い勤務日で追加を確定させない（409）")
    void 試練63_ADDの検証後に勤務枠が移動したら拒否() throws Exception {
        assertAddRejectedAfterSlotChange("UPDATE shift_slots SET slot_date = '2026-07-15' WHERE id = ?");
    }

    @Test
    @DisplayName("試練63b ADD の事前検証の後、勤務枠のロックまでに枠が削除されたら、追加を確定させない（409）")
    void 試練63b_ADDの検証後に勤務枠が削除されたら拒否() throws Exception {
        assertAddRejectedAfterSlotChange("UPDATE shift_slots SET deleted_at = NOW() WHERE id = ?");
    }

    private void assertAddRejectedAfterSlotChange(String change) throws Exception {
        Long allocationId = allocation("50000");
        closeJune();
        LocalDate workDate = LocalDate.of(2026, 6, 15);
        long[] slot = publishedSlot(teamId, workDate, LocalTime.of(9, 0), LocalTime.of(13, 0), workerId);
        Map<String, Object> body = add(workerId, workDate, slot[1], slot[0], "4", "1200", 0, "締め後追加");

        CompletableFuture<Integer> future;
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            lockFiscalYear(holder);
            future = CompletableFuture.supplyAsync(() -> send(allocationId, body));
            Thread.sleep(2000);
            assertThat(future.isDone()).as("事前検証を通って年度行ロックを待つはず").isFalse();
            jdbc.update(change, slot[1]);
            holder.commit();
        }
        assertThat(future.get(60, TimeUnit.SECONDS)).isEqualTo(409);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM budget_monthly_close_corrections WHERE slot_id = ?",
                Integer.class, slot[1])).as("追加は確定しない").isZero();
        assertThat(journals(allocationId, SOURCE_CORRECTION)).isEmpty();
    }

    // ───────────── 試練76（Codex r8 P2）別の年度の訂正どうしは、欠番の command_id でデッドロックしない ─────────────
    // 年度行は年度ごとなので、別の年度の訂正は直列化されない。REPEATABLE READ で欠番の command_id を FOR UPDATE で読むと
    // 一意索引のギャップロックを取り、隣り合う command_id（同じギャップ）を持つ2件が、その後の INSERT で互いのギャップロックを
    // 待ってデッドロックする（片方が 500）。両者を締め記録のロックで待たせて「両方がギャップを読んだ後」にそろえてから解放する。

    @Test
    @DisplayName("試練76 別の年度の割当への訂正2件が、隣り合う command_id で同時に走ってもデッドロックせず両方 201")
    void 試練76_別年度の訂正は欠番command_idでデッドロックしない() throws Exception {
        Long[] lines = twoFiscalYearLines();
        // 締め記録を先に作っておく（締め記録の初回作成ではなく、command_id のギャップだけを試す）
        assertThat(send(lines[0], modify(lines[1], "1.5", "1200", 0, "事前の訂正"))).isEqualTo(201);
        assertThat(send(lines[2], modify(lines[3], "1.5", "1200", 0, "事前の訂正"))).isEqualTo(201);
        String[] commandIds = adjacentCommandIds();
        Map<String, Object> first = modify(lines[1], "2", "1200", 1, "別年度の同時訂正A");
        first.put("command_id", commandIds[0]);
        Map<String, Object> second = modify(lines[3], "2", "1200", 1, "別年度の同時訂正B");
        second.put("command_id", commandIds[1]);

        CompletableFuture<Integer> a;
        CompletableFuture<Integer> b;
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            // 締め記録の行（書込み TX が command_id の確認の直後にロックする）を握り、両者を command_id を読んだ後で待たせる
            lockCloseRecordsOf(holder, lines[0], lines[2]);
            a = CompletableFuture.supplyAsync(() -> send(lines[0], first));
            b = CompletableFuture.supplyAsync(() -> send(lines[2], second));
            Thread.sleep(2500);
            assertThat(a.isDone() || b.isDone()).as("両者とも締め記録のロックを待つはず").isFalse();
            // command_id を読んだ後の両者が、冪等キーの一意索引（欠番のギャップ）にロックを持っていない
            List<Map<String, Object>> commandLocks = jdbc.queryForList("SELECT LOCK_MODE, LOCK_DATA FROM performance_schema.data_locks "
                    + "WHERE OBJECT_NAME = 'budget_monthly_close_corrections' AND INDEX_NAME = 'uq_bmcc_command'");
            assertThat(commandLocks).as("欠番の command_id へのロック（ギャップロック）").isEmpty();
            holder.commit();
        }
        assertThat(a.get(60, TimeUnit.SECONDS)).isEqualTo(201);
        assertThat(b.get(60, TimeUnit.SECONDS)).isEqualTo(201);
        assertThat(journals(lines[0], SOURCE_CORRECTION)).hasSize(2);
        assertThat(journals(lines[2], SOURCE_CORRECTION)).hasSize(2);
    }

    @Test
    @DisplayName("試練76b 別の年度の割当への最初の訂正2件（締め記録・訂正行がまだ無い）が同時に走ってもデッドロックせず両方 201")
    void 試練76b_別年度の最初の訂正は同時でもデッドロックしない() throws Exception {
        Long[] lines = twoFiscalYearLines();
        String[] commandIds = adjacentCommandIds();
        Map<String, Object> first = modify(lines[1], "2", "1200", 0, "別年度の最初の訂正A");
        first.put("command_id", commandIds[0]);
        Map<String, Object> second = modify(lines[3], "2", "1200", 0, "別年度の最初の訂正B");
        second.put("command_id", commandIds[1]);

        CompletableFuture<Integer> a;
        CompletableFuture<Integer> b;
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            lockSlotsOf(holder, lines[1], lines[3]);
            a = CompletableFuture.supplyAsync(() -> send(lines[0], first));
            b = CompletableFuture.supplyAsync(() -> send(lines[2], second));
            Thread.sleep(2500);
            holder.commit();
        }
        assertThat(a.get(60, TimeUnit.SECONDS)).isEqualTo(201);
        assertThat(b.get(60, TimeUnit.SECONDS)).isEqualTo(201);
        assertThat(journals(lines[0], SOURCE_CORRECTION)).hasSize(1);
        assertThat(journals(lines[2], SOURCE_CORRECTION)).hasSize(1);
    }

    /** 別の年度の割当2つを締め、{割当1, 割当1の明細, 割当2, 割当2の明細} を返す。 */
    private Long[] twoFiscalYearLines() {
        Long alloc1 = allocation("50000");
        planned(alloc1, workerId, "1200", "4");
        Long[] fy2 = new Long[2];
        tx.executeWithoutResult(s -> {
            fy2[0] = insertFiscalYear(orgId, adminId);
            fy2[1] = insertCategory(fy2[0]);
        });
        Long alloc2 = allocation(orgId, teamId, fy2[0], fy2[1], "50000");
        planned(alloc2, workerId, "1200", "4");
        closeJune();
        return new Long[] {alloc1, consumptionIdOf(alloc1, "1200"), alloc2, consumptionIdOf(alloc2, "1200")};
    }

    /**
     * 一意索引の同じギャップに入る隣り合う command_id。既存のどの訂正よりも大きい値にする（時刻から作るので、同じ DB で
     * 先に走った試験の値より大きい）ため、2つの間に既存の行は無い。
     */
    private static String[] adjacentCommandIds() {
        long n = (System.currentTimeMillis() << 8) & 0x7FFFFFFFFFFFL;
        return new String[] {
                String.format("ffffffff-ffff-ffff-ffff-%012x", n),
                String.format("ffffffff-ffff-ffff-ffff-%012x", n + 1)};
    }

    private void lockCloseRecordsOf(Connection holder, Long... allocationIds) throws Exception {
        for (Long allocationId : allocationIds) {
            try (PreparedStatement ps = holder.prepareStatement(
                    "SELECT id FROM budget_monthly_close_records WHERE allocation_id = ? FOR UPDATE")) {
                ps.setLong(1, allocationId);
                ps.executeQuery().close();
            }
        }
    }

    private void lockSlotsOf(Connection holder, Long... consumptionIds) throws Exception {
        for (Long consumptionId : consumptionIds) {
            Long slotId = jdbc.queryForObject("SELECT slot_id FROM shift_budget_consumptions WHERE id = ?", Long.class,
                    consumptionId);
            try (PreparedStatement ps = holder.prepareStatement("SELECT id FROM shift_slots WHERE id = ? FOR UPDATE")) {
                ps.setLong(1, slotId);
                ps.executeQuery().close();
            }
        }
    }

    private void lockFiscalYear(Connection holder) throws Exception {
        try (PreparedStatement ps = holder.prepareStatement(
                "SELECT id FROM budget_fiscal_years WHERE id = ? FOR UPDATE")) {
            ps.setLong(1, fiscalYearId);
            ps.executeQuery().close();
        }
    }

    private int send(Long allocationId, Map<String, Object> body) {
        try {
            return postCorrection(adminId, allocationId, body).andReturn().getResponse().getStatus();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
