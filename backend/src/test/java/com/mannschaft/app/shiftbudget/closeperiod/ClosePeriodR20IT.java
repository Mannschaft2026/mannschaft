package com.mannschaft.app.shiftbudget.closeperiod;

import com.mannschaft.app.budget.BudgetErrorCode;
import com.mannschaft.app.budget.service.BudgetFiscalYearService;
import com.mannschaft.app.common.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-260909-2152 Codex 検分 r20 の回帰（実DB）。
 *
 * <ul>
 *   <li>P1: 会計年度の削除と締めの段2 Post は年度行の FOR UPDATE で直列化し、削除済みの年度では Post が確定した中止
 *       （ABORTED(FY_DELETED)）を返して、段取り役が Abort で印を外す。再実行も例外で止まらない。</li>
 *   <li>P2: 日次バッチは、締めに失敗し続ける古い割当×期間の再試行を別枠で数え、後続の別割当の締めを止めない。</li>
 * </ul>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-260909-2152 r20 年度削除と締めの直列化・日次バッチの再試行枠（実DB）")
class ClosePeriodR20IT extends ClosePeriodTestBase {

    @Autowired private BudgetFiscalYearService fiscalYearService;

    /** 別の会計年度（OPEN）と費目に紐づく 2026-04 の割当。戻り値 {fiscalYearId, allocationId}。 */
    private long[] aprilOnOwnFiscalYear() {
        Long fy = tx.execute(s -> insertFiscalYear(orgId, "2026-04-01", "2027-03-31", "OPEN"));
        Long category = tx.execute(s -> insertCategory(fy));
        Long allocationId = allocation(orgId, teamId, fy, category, d("2026-04-01"), d("2026-04-30"));
        return new long[] {fy, allocationId};
    }

    @Test
    @DisplayName("r20 P1 Prepare の後に年度が論理削除されたら、Post は ABORTED(FY_DELETED) を確定し、Abort で印が外れる。再実行も例外で止まらない")
    void 削除済み年度はPostが中止を確定し印が外れる() throws Exception {
        long[] ids = aprilOnOwnFiscalYear();
        Long fy = ids[0];
        Long allocationId = ids[1];
        long[] s = worked(d("2026-04-10"), workerId);
        // Prepare（印付け）のコミット後・Post の前に、年度の削除（論理削除）がコミットされた状態を作る
        doAnswer(inv -> {
            jdbc.update("UPDATE budget_fiscal_years SET deleted_at = NOW() WHERE id = ?", fy);
            return inv.callRealMethod();
        }).when(hooks).afterPrepared(eq(allocationId), any());

        close("2026-04").andExpect(status().isOk());

        assertThat(postings(allocationId)).extracting(p -> p.get("outcome")).containsExactly("ABORTED");
        assertThat(postings(allocationId).get(0).get("reason")).isEqualTo("FY_DELETED");
        assertThat(closeEvents(allocationId)).extracting(e -> e.get("state")).containsExactly("ABORTED");
        assertThat(markedCount(allocationId)).as("印が外れる（締め途中のまま止まらない）").isZero();
        assertThat(liveStatus(s[1], workerId)).isEqualTo("PLANNED");
        assertThat(journals(allocationId)).isEmpty();
        assertThat(failedEvents(orgId, "POST_FY_DELETED")).isEqualTo(1);
        assertThat(failedEvents(orgId, "JOURNAL_CONFLICT")).as("仕訳衝突とは区別する").isZero();

        // 再実行: 新しい試行も確定した中止で終わり、例外（CLOSE_FAILED）にならず印も残らない
        close("2026-04").andExpect(status().isOk());
        assertThat(closeEvents(allocationId)).extracting(e -> e.get("state")).containsExactly("ABORTED", "ABORTED");
        assertThat(markedCount(allocationId)).isZero();
        assertThat(failedEvents(orgId, "CLOSE_FAILED")).isZero();
        assertThat(failedEvents(orgId, "POST_FY_DELETED")).isEqualTo(2);
    }

    @Test
    @DisplayName("r20 P1 年度の削除が年度行を握っている間の Post は待ち、削除の確定後は ABORTED(FY_DELETED)（削除済み年度に仕訳なし・印外れ）")
    void 年度削除とPostの並行_削除先行() throws Exception {
        long[] ids = aprilOnOwnFiscalYear();
        Long fy = ids[0];
        Long allocationId = ids[1];
        worked(d("2026-04-10"), workerId);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        // BudgetFiscalYearService#delete と同じく、年度行を FOR UPDATE で取ってから論理削除する
        CompletableFuture<Void> fyDelete = CompletableFuture.runAsync(() -> tx.executeWithoutResult(st -> {
            jdbc.queryForObject("SELECT id FROM budget_fiscal_years WHERE id = ? FOR UPDATE", Long.class, fy);
            jdbc.update("UPDATE budget_fiscal_years SET deleted_at = NOW() WHERE id = ?", fy);
            locked.countDown();
            try {
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
        CompletableFuture<Void> closing = CompletableFuture.runAsync(() -> {
            try {
                close("2026-04");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        Thread.sleep(1500);
        release.countDown();
        fyDelete.get(30, TimeUnit.SECONDS);
        closing.get(30, TimeUnit.SECONDS);

        assertThat(journals(allocationId)).as("削除済み年度に仕訳なし").isEmpty();
        assertThat(postings(allocationId)).extracting(p -> p.get("reason")).containsExactly("FY_DELETED");
        assertThat(closeEvents(allocationId)).extracting(e -> e.get("state")).containsExactly("ABORTED");
        assertThat(markedCount(allocationId)).isZero();
    }

    @Test
    @DisplayName("r20 P2 日次バッチ: 締めに失敗し続ける36期間（各割当の先頭の未締め期間）があっても、翌日以降は再試行の別枠で数え、後続の別割当を締める")
    void 失敗し続ける古いキーが後続の別割当の締めを止めない() {
        // 閉鎖済み年度に紐づく割当を、異なる36期間（2023-01〜2025-12）に1つずつ置く。どれも締めると ABORTED(FY_CLOSED)
        Long closedFy = tx.execute(s -> insertFiscalYear(orgId, "2023-01-01", "2025-12-31", "CLOSED"));
        Long closedCategory = tx.execute(s -> insertCategory(closedFy));
        List<Long> failing = new ArrayList<>();
        for (int i = 0; i < 36; i++) {
            YearMonth month = YearMonth.of(2023, 1).plusMonths(i);
            failing.add(allocation(orgId, teamId, closedFy, closedCategory, month.atDay(1), month.atEndOfMonth()));
        }
        // 後続の正常な割当（2026-04。OPEN 年度）
        Long healthy = allocation(d("2026-04-01"), d("2026-04-30"));
        long[] s = worked(d("2026-04-10"), workerId);

        coordinator.closeAll(d("2026-05-01"));
        assertThat(failedEvents(orgId, "POST_FY_CLOSED")).as("前提: 初回は36期間がすべて失敗する").isEqualTo(36);

        coordinator.closeAll(d("2026-05-02"));
        assertThat(closedEvents(healthy)).as("失敗の再試行が新規の枠を使い切らず、後続の割当を締める")
                .extracting(e -> e.get("target_month")).containsExactly("2026-04");
        assertThat(liveStatus(s[1], workerId)).isEqualTo("CONFIRMED");
        assertThat(failedEvents(orgId, "POST_FY_CLOSED")).as("再試行は別枠の上限（12キー）まで")
                .isEqualTo(36 + 12);
        assertThat(closedEvents(failing.get(0))).isEmpty();
    }

    @Test
    @DisplayName("r21 P1 年度の削除がスナップショットを作った後に Post が仕訳をコミットしても、削除は年度行ロック後のロック読みで仕訳を見つけて拒否する（REPEATABLE READ）")
    void 年度削除とPostの並行_Post先行は削除を拒否する() throws Exception {
        long[] ids = aprilOnOwnFiscalYear();
        Long fy = ids[0];
        Long allocationId = ids[1];
        worked(d("2026-04-10"), workerId);
        CountDownLatch snapshotTaken = new CountDownLatch(1);
        CountDownLatch posted = new CountDownLatch(1);
        CompletableFuture<Throwable> deleting = CompletableFuture.supplyAsync(() -> {
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(adminId.toString(), null, List.of()));
            try {
                tx.executeWithoutResult(st -> {
                    // 削除処理の最初の通常読み（findById）と同じく、ここで REPEATABLE READ の読み取りスナップショットを作る（仕訳 0 件）
                    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM budget_transactions WHERE fiscal_year_id = ?",
                            Long.class, fy)).isZero();
                    snapshotTaken.countDown();
                    try {
                        assertThat(posted.await(30, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                    // 同じ TX（スナップショットを持ったまま）で、Post のコミット後に年度を削除する
                    fiscalYearService.delete(fy);
                });
                return null;
            } catch (Throwable t) {
                return t;
            } finally {
                SecurityContextHolder.clearContext();
            }
        });
        assertThat(snapshotTaken.await(10, TimeUnit.SECONDS)).isTrue();
        close("2026-04").andExpect(status().isOk());
        assertThat(journals(allocationId)).as("前提: Post が先に仕訳をコミットした").hasSize(1);
        posted.countDown();

        Throwable failure = deleting.get(30, TimeUnit.SECONDS);
        // 認可・年度の取得など別の理由の拒否では合格させない。先行コミットされた仕訳をロック読みで検出した拒否（BUDGET_020）だけを認める
        assertThat(failure).as("取引のある年度は削除しない（BUDGET_020）")
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(BudgetErrorCode.BUDGET_020));
        assertThat(jdbc.queryForObject("SELECT deleted_at IS NULL FROM budget_fiscal_years WHERE id = ?", Boolean.class, fy))
                .as("年度は論理削除されない").isTrue();
        assertThat(closedEvents(allocationId)).hasSize(1);
    }

    @Test
    @DisplayName("r21 P2 日次バッチの再試行枠は最後の失敗が古い順に回し、失敗し続ける12期間が枠を独占しない（13番目の別割当も原因を除けば締まる）")
    void 再試行枠は最後の失敗が古い順に回る() {
        // 恒久的に失敗する12期間（閉鎖済み年度 A。2023-01〜2023-12）
        Long closedFy = tx.execute(s -> insertFiscalYear(orgId, "2023-01-01", "2023-12-31", "CLOSED"));
        Long closedCategory = tx.execute(s -> insertCategory(closedFy));
        for (int i = 0; i < 12; i++) {
            YearMonth month = YearMonth.of(2023, 1).plusMonths(i);
            allocation(orgId, teamId, closedFy, closedCategory, month.atDay(1), month.atEndOfMonth());
        }
        // 13番目の期間（2024-01）は別の年度 B。初回は閉鎖中で失敗し、その後に再オープンされる
        Long laterFy = tx.execute(s -> insertFiscalYear(orgId, "2024-01-01", "2024-12-31", "CLOSED"));
        Long laterCategory = tx.execute(s -> insertCategory(laterFy));
        Long recovered = allocation(orgId, teamId, laterFy, laterCategory, d("2024-01-01"), d("2024-01-31"));

        coordinator.closeAll(d("2026-05-01"));
        assertThat(failedEvents(orgId, "POST_FY_CLOSED")).as("前提: 初回は13期間がすべて失敗する").isEqualTo(13);
        setFiscalYearStatus(laterFy, "OPEN");

        coordinator.closeAll(d("2026-05-02"));
        coordinator.closeAll(d("2026-05-03"));
        assertThat(closedEvents(recovered)).as("再試行枠が回ってきて、原因を除いた13番目の期間が締まる")
                .extracting(e -> e.get("target_month")).containsExactly("2024-01");
    }
}
