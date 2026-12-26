package com.mannschaft.app.shiftbudget;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.shiftbudget.batch.ShiftBudgetRetryBatchJob;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetRetryExecutor;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetFailedEventService;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetRetryClaim;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doAnswer;

/**
 * CMP-260909-2152 試練 32・37 — 再試行の claim（着手権）と条件付き結果記録を実 DB で検査する。
 *
 * <p>確定設計 r3(2)・r4-3:</p>
 * <ul>
 *   <li>claim は shiftbudget TX の<b>状態条件付き UPDATE</b>で RETRYING＋retry_count++ とし、
 *       retry_count を試行番号として返す。RETRYING でリース（10 分）が切れていなければ 409。</li>
 *   <li>recordResult は {@code WHERE id=? AND status='RETRYING' AND retry_count=?} の条件付き UPDATE。
 *       0 行なら結果を捨てる（旧実行が新実行の結果や手動解決を上書きしない）。</li>
 *   <li>手動 API とバッチは同じ段取り役を通り、同時に claim しても一方は 409 かスキップ。</li>
 * </ul>
 */
@DisplayName("CMP-260909-2152 試練32・37 再試行の claim と条件付き結果記録（実DB・並行）")
class ShiftBudgetRetryClaimConcurrencyIT extends ShiftBudgetCmp2152RealDbTestBase {

    @Autowired private ShiftBudgetFailedEventService failedEventService;
    @Autowired private ShiftBudgetRetryExecutor retryExecutor;

    // ═══════════════════════════ 試練32 ═══════════════════════════

    @Test
    @DisplayName("試練32 同じ失敗イベントを 2 スレッドが同時に claim すると、一方だけが着手し他方は 409")
    void 同時claimは一方だけが着手する() throws Exception {
        Long eventId = seedNotificationEvent(seedAllocation("10000", "8000", "0"));

        CyclicBarrier start = new CyclicBarrier(2);
        List<ShiftBudgetRetryClaim> claims = new CopyOnWriteArrayList<>();
        List<BusinessException> conflicts = new CopyOnWriteArrayList<>();
        List<Throwable> unexpected = new CopyOnWriteArrayList<>();
        Runnable task = () -> {
            try {
                start.await(30, TimeUnit.SECONDS);
                claims.add(failedEventService.claim(eventId));
            } catch (BusinessException e) {
                conflicts.add(e);
            } catch (Throwable t) {
                unexpected.add(t);
            }
        };
        Thread a = new Thread(task, "cmp2152-claim-A");
        Thread b = new Thread(task, "cmp2152-claim-B");
        a.start();
        b.start();
        a.join(60_000);
        b.join(60_000);

        assertThat(unexpected).as("claim は業務例外（409）以外で落ちてはならない").isEmpty();
        assertThat(claims).as("着手できるのは 1 スレッドだけ").hasSize(1);
        assertThat(conflicts).as("もう一方は実行中リース内として 409 で拒否される").hasSize(1);
        assertThat(claims.get(0).attempt()).as("初回着手の試行番号は 1").isEqualTo(1);
        assertThat(failedEventStatus(eventId)).isEqualTo("RETRYING");
        assertThat(failedEventRetryCount(eventId)).as("二重着手なら 2 になる").isEqualTo(1);
    }

    @Test
    @DisplayName("試練32 リースが切れた RETRYING は再 claim でき、試行番号が進む")
    void リース切れは再claimできる() {
        Long eventId = seedNotificationEvent(seedAllocation("10000", "8000", "0"));

        ShiftBudgetRetryClaim first = failedEventService.claim(eventId);
        expireLease(eventId);
        ShiftBudgetRetryClaim second = failedEventService.claim(eventId);

        assertThat(first.attempt()).isEqualTo(1);
        assertThat(second.attempt()).as("実行者が落ちたまま放置された行を救えないと永久に RETRYING で固まる").isEqualTo(2);
        assertThat(failedEventRetryCount(eventId)).isEqualTo(2);
        assertThat(failedEventStatus(eventId)).isEqualTo("RETRYING");
    }

    @Test
    @DisplayName("試練32 リース内の RETRYING へ手動再試行すると 409 で、実行もされず回数も増えない")
    void リース内の手動再試行は409() throws Exception {
        Long allocationId = seedAllocation("10000", "8000", "0");
        Long eventId = seedNotificationEvent(allocationId);
        failedEventService.claim(eventId); // バッチ側が着手中の状態を作る
        java.util.function.IntSupplier resendCalls = () -> resendCount(allocationId);

        int status = manualRetry(eventId);

        assertThat(status).as("実行中の行を手動で二重実行させない").isEqualTo(409);
        assertThat(resendCalls.getAsInt()).as("409 なら再送そのものが走ってはならない").isZero();
        assertThat(failedEventRetryCount(eventId)).isEqualTo(1);
        assertThat(failedEventStatus(eventId)).isEqualTo("RETRYING");
    }

    @Test
    @DisplayName("試練32 手動再試行の実行中にバッチが走っても、バッチは待たずにスキップし再送は 1 回だけ")
    void 手動実行中のバッチはスキップする() throws Exception {
        Long allocationId = seedAllocation("10000", "8000", "0");
        Long eventId = seedNotificationEvent(allocationId);

        // 手動再試行を「通知の再送（通知行の INSERT）」の途中で止める。BeanOverride を増やさない（規約 31 の構成キー）ため、
        // 試練06 と同じく実 DB の一時トリガで、この割当の通知行の INSERT に受信者の users 行の FOR UPDATE を取らせ、
        // 別トランザクションがその行を握っている間だけ待たせる。
        String trigger = "trg_test_cmp2152_hold_resend_" + allocationId;
        jdbc.execute("CREATE TRIGGER " + trigger + " BEFORE INSERT ON notifications FOR EACH ROW "
                + "BEGIN IF NEW.source_type = 'SHIFT_BUDGET_ALLOCATION' AND NEW.source_id = " + allocationId + " THEN "
                + "SELECT id INTO @cmp2152_hold FROM users WHERE id = " + budgetAdminId + " FOR UPDATE; END IF; END");
        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch releaseManual = new CountDownLatch(1);
        Thread holder = new Thread(() -> transactionTemplate.executeWithoutResult(st -> {
            jdbc.queryForList("SELECT id FROM users WHERE id = ? FOR UPDATE", Long.class, budgetAdminId);
            holding.countDown();
            try {
                releaseManual.await(60, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }), "cmp2152-resend-holder");
        AtomicReference<Integer> manualStatus = new AtomicReference<>();
        Thread manual = new Thread(() -> {
            try {
                manualStatus.set(manualRetry(eventId));
            } catch (Exception e) {
                manualStatus.set(-1);
            }
        }, "cmp2152-manual");
        try {
            holder.start();
            assertThat(holding.await(30, TimeUnit.SECONDS)).isTrue();
            manual.start();
            assertThat(awaitLockWait(30)).as("手動再試行が実行段（通知の再送）に入れないと競合を作れない").isTrue();

            CountDownLatch batchDone = new CountDownLatch(1);
            Thread batch = new Thread(() -> {
                try {
                    new ShiftBudgetRetryBatchJob(failedEventRepository, retryExecutor).run();
                } finally {
                    batchDone.countDown();
                }
            }, "cmp2152-batch");
            batch.start();
            boolean batchFinishedWhileManualRunning = batchDone.await(10, TimeUnit.SECONDS);

            releaseManual.countDown();
            holder.join(60_000);
            manual.join(60_000);
            batch.join(60_000);

            assertThat(batchFinishedWhileManualRunning)
                    .as("claim を TX 外で確定させていないと、バッチは手動側の行ロックで待たされる（実行中に TX を張りっぱなし）")
                    .isTrue();
        } finally {
            releaseManual.countDown();
            jdbc.execute("DROP TRIGGER IF EXISTS " + trigger);
        }
        assertThat(resendCount(allocationId)).as("同じ失敗イベントの再送が 2 回走ってはならない").isEqualTo(1);

        assertThat(manualStatus.get()).isEqualTo(200);
        assertThat(failedEventRetryCount(eventId)).isEqualTo(1);
        assertThat(failedEventStatus(eventId)).isEqualTo("SUCCEEDED");
    }

    // ═══════════════════════════ 試練37 ═══════════════════════════

    @Test
    @DisplayName("試練37 旧実行 A の失敗結果は、後から着手した実行 B の SUCCEEDED を上書きしない（0 行で破棄）")
    void 旧実行の結果は新実行を上書きしない() {
        Long eventId = seedNotificationEvent(seedAllocation("10000", "8000", "0"));

        ShiftBudgetRetryClaim a = failedEventService.claim(eventId);
        expireLease(eventId);
        ShiftBudgetRetryClaim b = failedEventService.claim(eventId);

        boolean appliedB = failedEventService.recordResult(eventId, b.attempt(), true, null, null);
        boolean appliedA = failedEventService.recordResult(eventId, a.attempt(), false, "CMP2152 旧実行の失敗", null);

        assertThat(appliedB).isTrue();
        assertThat(appliedA).as("試行番号が古い結果は条件付き UPDATE で 0 行になり捨てられる").isFalse();
        assertThat(failedEventStatus(eventId)).isEqualTo("SUCCEEDED");
        assertThat(failedEventRetryCount(eventId)).isEqualTo(2);
        assertThat((String) failedEventRow(eventId).get("error_message"))
                .as("旧実行のエラーで成功記録が汚れてはならない")
                .isNotEqualTo("CMP2152 旧実行の失敗");
    }

    @Test
    @DisplayName("試練37 実行中に手動解決されたら、実行側の結果（失敗・成功とも）は捨てられ MANUAL_RESOLVED が残る")
    void 実行中の手動解決は保持される() throws Exception {
        Long eventId = seedNotificationEvent(seedAllocation("10000", "8000", "0"));

        ShiftBudgetRetryClaim running = failedEventService.claim(eventId);
        int resolveStatus = manualResolve(eventId);

        boolean appliedFailure = failedEventService.recordResult(eventId, running.attempt(), false, "CMP2152 実行側の失敗", null);
        boolean appliedSuccess = failedEventService.recordResult(eventId, running.attempt(), true, null, null);

        assertThat(resolveStatus).isEqualTo(200);
        assertThat(appliedFailure).as("手動解決後に実行側の失敗で PENDING へ戻すとバッチが再び拾ってしまう").isFalse();
        assertThat(appliedSuccess).isFalse();
        assertThat(failedEventStatus(eventId)).isEqualTo("MANUAL_RESOLVED");
    }

    // ───────────── ヘルパー ─────────────

    /** 外部境界（通知配送）だけを止めた NOTIFICATION_SEND 失敗イベント。再送の入口は既存の再送サービス。 */
    private Long seedNotificationEvent(Long allocationId) {
        String payload = "{\"user_ids\":[" + budgetAdminId + "],\"type\":\"SHIFT_BUDGET_THRESHOLD_ALERT\","
                + "\"threshold_percent\":80,\"source_type\":\"SHIFT_BUDGET_ALLOCATION\","
                + "\"source_id\":" + allocationId + ",\"scope_id\":" + orgId + "}";
        return seedFailedEvent(ShiftBudgetFailedEventType.NOTIFICATION_SEND, allocationId, payload);
    }

    /** この割当を発生源とする通知行の数（再送が実行された回数。受信者は 1 名）。 */
    private int resendCount(Long allocationId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE source_type = 'SHIFT_BUDGET_ALLOCATION' "
                + "AND source_id = ?", Integer.class, allocationId);
        return n == null ? 0 : n;
    }

    /** 行ロック待ちのトランザクションが現れるまで待つ（手動再試行が通知行の INSERT で止まったことの確認）。 */
    private boolean awaitLockWait(int seconds) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline) {
            Integer waiting = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.INNODB_TRX WHERE trx_state = 'LOCK WAIT'", Integer.class);
            if (waiting != null && waiting > 0) {
                return true;
            }
            Thread.sleep(100);
        }
        return false;
    }
}
