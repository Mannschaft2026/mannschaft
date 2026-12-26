package com.mannschaft.app.safetycheck;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.safetycheck.dto.RespondRequest;
import com.mannschaft.app.safetycheck.service.SafetyCheckService;
import com.mannschaft.app.safetycheck.service.SafetyResponseService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * 終了・リマインド・回答が同時に走っても、終了が取り消されず、終了後の回答・催促・二重回答が残らないことを
 * 実 DB で確かめる（CMP-261226-0027）。
 *
 * <p>先の操作のトランザクションを開いたまま後の操作を別スレッドで始め、行ロックで待っていることを
 * {@code performance_schema.data_lock_waits} で観測してから先をコミットする（時間待ちで順序を作らない）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("安否確認の並行操作（CMP-261226-0027）")
class SafetyCheckConcurrencyIT extends AbstractMySqlIntegrationTest {

    private static final long TIMEOUT_SECONDS = 30;
    private static final String SUCCESS = "成功";

    @Autowired
    private SafetyCheckService safetyCheckService;

    @Autowired
    private SafetyResponseService safetyResponseService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @PersistenceContext
    private EntityManager em;

    private ExecutorService executor;
    private SafetyCheckTestFixtures fixtures;
    private Long checkId;

    @BeforeEach
    void setUp() {
        executor = Executors.newFixedThreadPool(2);
        fixtures = transactionTemplate.execute(tx -> SafetyCheckTestFixtures.create(em, ScopeType.TEAM));
        checkId = insertCheck();
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
        fixtures.deleteCommitted(jdbcTemplate);
    }

    @Test
    @DisplayName("終了の確定を待っていたリマインドは 409 SAFETY_002 になり、終了は取り消されない")
    void 終了中のリマインド() throws Exception {
        assertThat(whileHolding(this::close, "safety_checks", this::remind)).isEqualTo("SAFETY_002");

        assertThat(check()).containsEntry("status", "CLOSED").containsEntry("last_reminder_at", null)
                .containsEntry("closed_by", fixtures.adminId());
    }

    @Test
    @DisplayName("リマインドの確定を待っていた終了は成功し、リマインドの時刻も残る")
    void リマインド中の終了() throws Exception {
        assertThat(whileHolding(this::remind, "safety_checks", this::close)).isEqualTo(SUCCESS);

        assertThat(check()).containsEntry("status", "CLOSED");
        assertThat(check().get("last_reminder_at")).isNotNull();
    }

    @Test
    @DisplayName("終了の確定を待っていた回答は 409 SAFETY_002 になり、保存されない")
    void 終了中の回答() throws Exception {
        assertThat(whileHolding(this::close, "safety_checks", () -> respond(fixtures.memberAId())))
                .isEqualTo("SAFETY_002");

        assertThat(responseCount()).isZero();
    }

    @Test
    @DisplayName("回答どうしは待たせ合わず、終了は受け付け中の回答の確定を待ってから成功する")
    void 回答中の回答と終了() throws Exception {
        String closed = whileHolding(() -> {
            respond(fixtures.memberAId());
            // 1人目の回答が未確定のまま、2人目の回答が最後まで終わる
            assertThat(resultOf(start(() -> respond(fixtures.memberBId())))).isEqualTo(SUCCESS);
        }, "safety_checks", this::close);

        assertThat(closed).isEqualTo(SUCCESS);
        assertThat(check()).containsEntry("status", "CLOSED");
        assertThat(responseCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("同じ人の同時の二重回答は、片方だけ保存され、もう片方は 409 SAFETY_003")
    void 同一人の同時二重回答() throws Exception {
        assertThat(whileHolding(() -> respond(fixtures.memberAId()), "safety_responses",
                () -> respond(fixtures.memberAId()))).isEqualTo("SAFETY_003");

        assertThat(responseCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("同時の二重リマインドは、片方だけ送られ、もう片方は 409 SAFETY_011")
    void 同時の二重リマインド() throws Exception {
        assertThat(whileHolding(this::remind, "safety_checks", this::remind)).isEqualTo("SAFETY_011");
    }

    // ── 並行の組み立て ────────────────────────────────────────────────────

    /**
     * first を実行して未確定のまま second を始め、second が table の行ロックを待つのを見てから first を確定する。
     *
     * @return second の結果（成功、または業務エラーのコード）
     */
    private String whileHolding(ThrowingRunnable first, String table, ThrowingRunnable second) throws Exception {
        Future<String> contender = transactionTemplate.execute(tx -> {
            runUnchecked(first);
            em.flush();
            Future<String> started = start(second);
            await(table + " の行ロック待ち").atMost(Duration.ofSeconds(TIMEOUT_SECONDS))
                    .pollInterval(Duration.ofMillis(50))
                    .until(() -> {
                        assertThat(started.isDone()).as("ロックを待たずに終わった").isFalse();
                        return lockWaits(table) > 0;
                    });
            return started;
        });
        return resultOf(contender);
    }

    private Future<String> start(ThrowingRunnable action) {
        return executor.submit(() -> {
            try {
                action.run();
                return SUCCESS;
            } catch (BusinessException e) {
                return e.getErrorCode().getCode();
            }
        });
    }

    private static String resultOf(Future<String> future) throws Exception {
        return future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    private int lockWaits(String table) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM performance_schema.data_lock_waits w "
                + "JOIN performance_schema.data_locks l "
                + "ON l.ENGINE = w.ENGINE AND l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID "
                + "WHERE l.OBJECT_SCHEMA = DATABASE() AND l.LOCK_TYPE = 'RECORD' AND l.OBJECT_NAME = ?",
                Integer.class, table);
    }

    private static void runUnchecked(ThrowingRunnable action) {
        try {
            action.run();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    // ── 操作と観測 ────────────────────────────────────────────────────────

    private void close() {
        safetyCheckService.closeSafetyCheck(checkId, fixtures.adminId());
    }

    private void remind() {
        safetyCheckService.sendReminder(checkId, fixtures.adminId());
    }

    private void respond(Long userId) {
        safetyResponseService.respond(checkId, new RespondRequest("SAFE", null, null, null, null, null), userId);
    }

    /** 発動の通知を挟まないよう、受付中の安否確認を直接入れる。 */
    private Long insertCheck() {
        jdbcTemplate.update("INSERT INTO safety_checks (scope_type, scope_id, title, is_drill, status, "
                + "total_target_count, admin_24h_notified, created_by, created_at, updated_at) "
                + "VALUES ('TEAM', ?, '並行', 0, 'ACTIVE', 4, 0, ?, UTC_TIMESTAMP(), UTC_TIMESTAMP())",
                fixtures.scopeId(), fixtures.adminId());
        return jdbcTemplate.queryForObject("SELECT id FROM safety_checks WHERE scope_type = 'TEAM' AND scope_id = ?",
                Long.class, fixtures.scopeId());
    }

    private Map<String, Object> check() {
        return jdbcTemplate.queryForMap(
                "SELECT status, closed_by, last_reminder_at FROM safety_checks WHERE id = ?", checkId);
    }

    private int responseCount() {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM safety_responses WHERE safety_check_id = ?",
                Integer.class, checkId);
    }
}
