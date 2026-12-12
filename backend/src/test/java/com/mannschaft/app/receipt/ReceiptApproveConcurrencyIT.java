package com.mannschaft.app.receipt;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.receipt.dto.VoidReceiptRequest;
import com.mannschaft.app.receipt.entity.ReceiptEntity;
import com.mannschaft.app.receipt.entity.ReceiptIssuerSettingsEntity;
import com.mannschaft.app.receipt.repository.ReceiptIssuerSettingsRepository;
import com.mannschaft.app.receipt.repository.ReceiptRepository;
import com.mannschaft.app.receipt.service.ReceiptService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.team.entity.TeamEntity;
import com.mannschaft.app.team.repository.TeamRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
 * <p>PR #3605 3回目検分 P1: 承認と無効化も同じ行ロック規約で直列化する。無効化がロックなしで読んだ（承認前の）
 * エンティティを保存すると、並行承認が確定した領収書番号・ISSUED を上書きし得るため、承認が領収書行を握った状態で
 * 無効化を走らせ、番号と無効化の監査値が両方残ることを確かめる。</p>
 *
 * <p>認可はモックしない（{@code ContextOverrideCensusGuardTest} が認可型の override を拒否する）。実在のチームを作り、
 * 操作者にそのチームの ADMIN（user_roles）と所属（memberships）を実データで割り当てて実 Bean で通す
 * （{@code ReceiptManageRoleMatrixIT} と同じ作り方）。本クラスに {@code @Transactional} は付けない（各スレッドが
 * 自前のトランザクションでコミットし、その結果を観測するため）。作った行は {@link #cleanUp()} で消す。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("PR #3605 P1 領収書の並行承認は採番を 1 回だけ確定させる")
class ReceiptApproveConcurrencyIT extends AbstractMySqlIntegrationTest {

    @Autowired private ReceiptService receiptService;
    @Autowired private ReceiptRepository receipts;
    @Autowired private ReceiptIssuerSettingsRepository issuerSettings;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private TeamRepository teams;
    @PersistenceContext private EntityManager em;

    private final List<Long> ownedReceiptIds = new ArrayList<>();
    private final List<Long> ownedSettingsIds = new ArrayList<>();
    private final List<Long> ownedTeamIds = new ArrayList<>();
    private final List<Long> ownedUserIds = new ArrayList<>();

    /** 1 件分のフィクスチャ（実在チーム・その ADMIN・発行者設定・下書き領収書）。 */
    private record Fixture(long scopeId, long adminUserId, long settingsId, long receiptId) { }

    @AfterEach
    void cleanUp() {
        ownedReceiptIds.forEach(id -> jdbc.update("DELETE FROM receipts WHERE id = ?", id));
        ownedSettingsIds.forEach(id -> jdbc.update("DELETE FROM receipt_issuer_settings WHERE id = ?", id));
        ownedUserIds.forEach(id -> {
            jdbc.update("DELETE FROM user_roles WHERE user_id = ?", id);
            jdbc.update("DELETE FROM memberships WHERE user_id = ?", id);
        });
        ownedTeamIds.forEach(id -> jdbc.update("DELETE FROM teams WHERE id = ?", id));
        ownedReceiptIds.clear();
        ownedSettingsIds.clear();
        ownedUserIds.clear();
        ownedTeamIds.clear();
    }

    /**
     * 実在のチームを作り、操作者をその ADMIN（user_roles）かつ所属者（memberships）にして、発行者設定と下書きを置く。
     * users 行は ID 帯で他試験と分け、残す（MfaItSupport と同じ扱い）。user_roles・memberships・チームは消す。
     */
    private Fixture prepare(String label) {
        long adminUserId = 9_212_120_000L + ThreadLocalRandom.current().nextLong(1_000_000L);
        long scopeId = teams.save(TeamEntity.builder()
                .slug("cmp3605-" + UUID.randomUUID().toString().substring(0, 16)).name("3605" + label)
                .visibility(TeamEntity.Visibility.MEMBERS_AND_ABOVE).supporterEnabled(true).build()).getId();
        ownedTeamIds.add(scopeId);
        ownedUserIds.add(adminUserId);
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            MembershipTestHelper.insertActiveUser(em, adminUserId);
            MembershipTestHelper.insertUserRole(em, adminUserId, "ADMIN", scopeId, null);
            MembershipTestHelper.insertMembership(em, adminUserId, ScopeType.TEAM, scopeId, RoleKind.MEMBER);
        });
        ReceiptIssuerSettingsEntity settings = issuerSettings.save(ReceiptIssuerSettingsEntity.builder()
                .scopeType(ReceiptScopeType.TEAM).scopeId(scopeId).issuerName("3605" + label + "発行元")
                .receiptNumberPrefix("P1-").nextReceiptNumber(1).build());
        ownedSettingsIds.add(settings.getId());
        ReceiptEntity draft = receipts.save(ReceiptEntity.builder().scopeType(ReceiptScopeType.TEAM).scopeId(scopeId)
                .status(ReceiptStatus.DRAFT).recipientName("3605" + label + "宛先").issuerName("3605" + label + "発行元")
                .description("3605" + label).amount(new BigDecimal("11000")).taxAmount(new BigDecimal("1000"))
                .amountExclTax(new BigDecimal("10000")).paymentDate(LocalDate.of(2026, 12, 1)).issuedBy(adminUserId)
                .build());
        ownedReceiptIds.add(draft.getId());
        return new Fixture(scopeId, adminUserId, settings.getId(), draft.getId());
    }

    /** 発行者設定行を別トランザクションで握り、release が来るまで離さない。 */
    private Future<?> holdSettings(ExecutorService pool, long settingsId, CountDownLatch locked, CountDownLatch release) {
        return pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            jdbc.queryForList("SELECT id FROM receipt_issuer_settings WHERE id = ? FOR UPDATE", settingsId);
            locked.countDown();
            try {
                if (!release.await(60, TimeUnit.SECONDS)) throw new IllegalStateException("解放待ちが時間切れ");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }));
    }

    @Test
    @DisplayName("同じ下書きへの並行承認 2 件は成功 1 件・後続は RECEIPT_019、採番は 1 回で番号は上書きされない")
    void 並行承認は採番を1回だけ確定させる() throws Exception {
        Fixture f = prepare("並行承認");
        long scopeId = f.scopeId();
        long issuerUserId = f.adminUserId();

        ExecutorService pool = Executors.newFixedThreadPool(3);
        CountDownLatch settingsLocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            // 発行者設定行を先に握る（承認 2 本を「状態確認の後・採番の前」で待たせる）。
            Future<?> holder = holdSettings(pool, f.settingsId(), settingsLocked, release);
            assertThat(settingsLocked.await(30, TimeUnit.SECONDS)).as("発行者設定行を先に握れた").isTrue();

            List<Future<?>> approvals = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                approvals.add(pool.submit(() -> receiptService.approveReceipt(
                        ReceiptScopeType.TEAM, scopeId, f.receiptId(), issuerUserId)));
            }
            awaitLockWaits(2);
            release.countDown();
            holder.get(60, TimeUnit.SECONDS);

            int successes = 0;
            List<String> failureCodes = new ArrayList<>();
            for (Future<?> approval : approvals) {
                try {
                    approval.get(60, TimeUnit.SECONDS);
                    successes++;
                } catch (ExecutionException ex) {
                    failureCodes.add(ex.getCause() instanceof BusinessException be
                            ? be.getErrorCode().getCode() : String.valueOf(ex.getCause()));
                }
            }

            assertThat(successes).as("成功は 1 件だけ（失敗: %s）", failureCodes).isEqualTo(1);
            assertThat(failureCodes).as("後続は下書きでない扱い").containsExactly("RECEIPT_019");
            assertThat(jdbc.queryForObject("SELECT next_receipt_number FROM receipt_issuer_settings WHERE id = ?",
                    Integer.class, f.settingsId())).as("採番は 1 回だけ").isEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT status FROM receipts WHERE id = ?", String.class, f.receiptId()))
                    .isEqualTo("ISSUED");
            assertThat(jdbc.queryForObject("SELECT receipt_number FROM receipts WHERE id = ?", String.class,
                    f.receiptId())).as("最初に採番した番号のまま（後続に上書きされない）").isEqualTo("P1-00001");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("承認が下書きを握っている間の無効化は承認の確定を待ち、領収書番号と無効化の監査値が両方残る")
    void 並行する承認と無効化は直列化され番号も監査値も上書きされない() throws Exception {
        Fixture f = prepare("承認と無効化");
        String reason = "3605並行無効化の理由";

        ExecutorService pool = Executors.newFixedThreadPool(3);
        CountDownLatch settingsLocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            Future<?> holder = holdSettings(pool, f.settingsId(), settingsLocked, release);
            assertThat(settingsLocked.await(30, TimeUnit.SECONDS)).as("発行者設定行を先に握れた").isTrue();

            // 承認を先に走らせ、領収書行を握ったまま発行者設定で待たせる。
            Future<?> approval = pool.submit(() -> receiptService.approveReceipt(
                    ReceiptScopeType.TEAM, f.scopeId(), f.receiptId(), f.adminUserId()));
            awaitLockWaits(1);
            // 無効化は承認前の状態を読めない（行ロック待ち）。ロックなしで読む実装なら承認前の下書きを読み、
            // 承認の確定後にその古いエンティティを保存して番号・ISSUED を消す。
            Future<?> voiding = pool.submit(() -> receiptService.voidReceipt(
                    ReceiptScopeType.TEAM, f.scopeId(), f.receiptId(), f.adminUserId(), new VoidReceiptRequest(reason)));
            awaitLockWaits(2);
            release.countDown();
            holder.get(60, TimeUnit.SECONDS);
            approval.get(60, TimeUnit.SECONDS);
            voiding.get(60, TimeUnit.SECONDS);

            var row = jdbc.queryForMap("SELECT status, receipt_number, voided_at, voided_by, voided_reason "
                    + "FROM receipts WHERE id = ?", f.receiptId());
            assertThat(row.get("status")).as("承認の確定は上書きされない").isEqualTo("ISSUED");
            assertThat(row.get("receipt_number")).as("確定した領収書番号は上書きされない").isEqualTo("P1-00001");
            assertThat(row.get("voided_at")).as("無効化の監査値が残る").isNotNull();
            assertThat(((Number) row.get("voided_by")).longValue()).isEqualTo(f.adminUserId());
            assertThat(row.get("voided_reason")).isEqualTo(reason);
            assertThat(jdbc.queryForObject("SELECT next_receipt_number FROM receipt_issuer_settings WHERE id = ?",
                    Integer.class, f.settingsId())).as("採番は 1 回だけ").isEqualTo(2);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("無効化が確定した下書きの承認は、ロック後の再判定で RECEIPT_008（無効化済み）として拒否し採番しない")
    void 無効化済みの下書きは承認しない() {
        Fixture f = prepare("無効化後の承認");
        receiptService.voidReceipt(ReceiptScopeType.TEAM, f.scopeId(), f.receiptId(), f.adminUserId(),
                new VoidReceiptRequest("先に無効化"));

        assertThatThrownBy(() -> receiptService.approveReceipt(
                        ReceiptScopeType.TEAM, f.scopeId(), f.receiptId(), f.adminUserId()))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode().getCode())
                .isEqualTo(ReceiptErrorCode.ALREADY_VOIDED.getCode());
        assertThat(jdbc.queryForObject("SELECT next_receipt_number FROM receipt_issuer_settings WHERE id = ?",
                Integer.class, f.settingsId())).as("採番しない").isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT receipt_number FROM receipts WHERE id = ?", String.class,
                f.receiptId())).isNull();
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
