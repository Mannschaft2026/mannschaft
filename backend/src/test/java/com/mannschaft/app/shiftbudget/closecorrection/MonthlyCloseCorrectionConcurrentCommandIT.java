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
