package com.mannschaft.app.receipt;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.receipt.entity.ReceiptEntity;
import com.mannschaft.app.receipt.entity.ReceiptIssuerSettingsEntity;
import com.mannschaft.app.receipt.repository.ReceiptIssuerSettingsRepository;
import com.mannschaft.app.receipt.repository.ReceiptRepository;
import com.mannschaft.app.receipt.service.ReceiptService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PR #3605 再検分 P1: 同じ下書き領収書への並行承認で、採番が 1 回だけ確定すること（実 MySQL・2 スレッド同時実行）。
 *
 * <p>F08.4「承認時採番」: DRAFT → ISSUED の遷移で領収書番号を採番する。状態確認と承認・採番が原子的でないと、
 * 並行 2 リクエストが両方とも DRAFT と判定し、発行者設定のロック待ちの後に 2 回採番して、先に成功応答で返した
 * 領収書番号を後続が別の番号で上書きする。</p>
 *
 * <p>偶然の通過で非原子実装を見逃さないよう、発行者設定行を別トランザクションで先に排他ロックしておき、
 * 承認 2 本がともにロック待ち（{@code information_schema.innodb_trx} の {@code LOCK WAIT}）に入ったのを
 * 観測してから解放する。非原子実装では 2 本とも DRAFT を読んだ状態で発行者設定を待つため両方成功し、
 * 原子実装では 1 本目が領収書行を握ったまま発行者設定を待ち、2 本目は領収書行で待つ。</p>
 *
 * <p>認可は本試験の対象外（{@code ReceiptManageRoleMatrixIT}・{@code ReceiptAuthzContractTest} が担う）なので
 * {@link AccessControlService} はモックする。本クラスに {@code @Transactional} は付けない（各スレッドが自前の
 * トランザクションでコミットし、その結果を観測するため）。作った行は {@link #cleanUp()} で消す。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("PR #3605 P1 領収書の並行承認は採番を 1 回だけ確定させる")
class ReceiptApproveConcurrencyIT extends AbstractMySqlIntegrationTest {

    @Autowired private ReceiptService receiptService;
    @Autowired private ReceiptRepository receipts;
    @Autowired private ReceiptIssuerSettingsRepository issuerSettings;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;
    @MockitoBean private AccessControlService accessControlService;

    private final List<Long> ownedReceiptIds = new ArrayList<>();
    private final List<Long> ownedSettingsIds = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        ownedReceiptIds.forEach(id -> jdbc.update("DELETE FROM receipts WHERE id = ?", id));
        ownedSettingsIds.forEach(id -> jdbc.update("DELETE FROM receipt_issuer_settings WHERE id = ?", id));
        ownedReceiptIds.clear();
        ownedSettingsIds.clear();
    }

    @Test
    @DisplayName("同じ下書きへの並行承認 2 件は成功 1 件・後続は RECEIPT_019、採番は 1 回で番号は上書きされない")
    void 並行承認は採番を1回だけ確定させる() throws Exception {
        long scopeId = 9_212_120_000L + ThreadLocalRandom.current().nextLong(1_000_000L);
        // issued_by は users への FK を持つため実在の利用者を置く（users 行は ID 帯で他試験と分け、残す。MfaItSupport と同じ扱い）。
        long issuerUserId = scopeId;
        new TransactionTemplate(transactionManager).executeWithoutResult(
                s -> MembershipTestHelper.insertActiveUser(em, issuerUserId));
        ReceiptIssuerSettingsEntity settings = issuerSettings.save(ReceiptIssuerSettingsEntity.builder()
                .scopeType(ReceiptScopeType.TEAM).scopeId(scopeId).issuerName("3605並行承認発行元")
                .receiptNumberPrefix("P1-").nextReceiptNumber(1).build());
        ownedSettingsIds.add(settings.getId());
        ReceiptEntity draft = receipts.save(ReceiptEntity.builder().scopeType(ReceiptScopeType.TEAM).scopeId(scopeId)
                .status(ReceiptStatus.DRAFT).recipientName("3605並行承認宛先").issuerName("3605並行承認発行元")
                .description("3605並行承認").amount(new BigDecimal("11000")).taxAmount(new BigDecimal("1000"))
                .amountExclTax(new BigDecimal("10000")).paymentDate(LocalDate.of(2026, 12, 1)).issuedBy(issuerUserId).build());
        ownedReceiptIds.add(draft.getId());

        ExecutorService pool = Executors.newFixedThreadPool(3);
        CountDownLatch settingsLocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            // 発行者設定行を先に握る（承認 2 本を「状態確認の後・採番の前」で待たせる）。
            Future<?> holder = pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
                jdbc.queryForList("SELECT id FROM receipt_issuer_settings WHERE id = ? FOR UPDATE", settings.getId());
                settingsLocked.countDown();
                try {
                    if (!release.await(60, TimeUnit.SECONDS)) throw new IllegalStateException("解放待ちが時間切れ");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }));
            assertThat(settingsLocked.await(30, TimeUnit.SECONDS)).as("発行者設定行を先に握れた").isTrue();

            List<Future<?>> approvals = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                approvals.add(pool.submit(() -> receiptService.approveReceipt(
                        ReceiptScopeType.TEAM, scopeId, draft.getId(), issuerUserId)));
            }
            awaitLockWaits(2);
            release.countDown();
            holder.get(60, TimeUnit.SECONDS);

            int successes = 0;
            List<String> failureCodes = new ArrayList<>();
            for (Future<?> f : approvals) {
                try {
                    f.get(60, TimeUnit.SECONDS);
                    successes++;
                } catch (ExecutionException ex) {
                    failureCodes.add(ex.getCause() instanceof BusinessException be
                            ? be.getErrorCode().getCode() : String.valueOf(ex.getCause()));
                }
            }

            assertThat(successes).as("成功は 1 件だけ（失敗: %s）", failureCodes).isEqualTo(1);
            assertThat(failureCodes).as("後続は下書きでない扱い").containsExactly("RECEIPT_019");
            assertThat(jdbc.queryForObject("SELECT next_receipt_number FROM receipt_issuer_settings WHERE id = ?",
                    Integer.class, settings.getId())).as("採番は 1 回だけ").isEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT status FROM receipts WHERE id = ?", String.class, draft.getId()))
                    .isEqualTo("ISSUED");
            assertThat(jdbc.queryForObject("SELECT receipt_number FROM receipts WHERE id = ?", String.class,
                    draft.getId())).as("最初に採番した番号のまま（後続に上書きされない）").isEqualTo("P1-00001");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    /** 自分以外のトランザクションが n 本ロック待ちに入るまで待つ（固定時間の待機で順序を仮定しない）。 */
    private void awaitLockWaits(int n) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            Integer waits = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.innodb_trx WHERE trx_state = 'LOCK WAIT'", Integer.class);
            if (waits != null && waits >= n) return;
            Thread.sleep(50);
        }
        throw new AssertionError("承認 " + n + " 本がロック待ちに入らなかった");
    }
}
