package com.mannschaft.app.common.storage.quota;

import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.LockDataPageResidency;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * CMP-261217-0206 試練（第 1 陣・Service）: 容量の契約への並行な増減が使用量を失わず、上限の判定もロック後の最新の使用量で
 * 行うこと（実 MySQL）。AC-1〜8・10・36a・36b・39a〜d・41。
 *
 * <p>型は {@link StorageQuotaConcurrentUploadIT}（CMP-261207-0834）と同じ。偶然の通過を避けるため、先に別の取引で契約行を
 * 握り（未コミット）、試す取引が契約行のロック待ちに入ったことを {@code performance_schema.data_lock_waits} で観測してから
 * 解放する。古い実装は、ロック待ちの前に（または同じ取引の先読みで）契約の Entity を永続化コンテキストへ載せ、
 * {@code findForUpdate} がロックを取っても同じ管理中のインスタンス（ロック前の古い使用量）を返すので、待機中にコミットされた
 * 増減を上書きで失い、上限の判定も古い使用量で行う。</p>
 *
 * <p>「先読み」は同じ取引で {@code checkQuota} を先に呼ぶこと（動画の経路 A2・A5 が残す設計。Codex 重大④）。
 * 試す側は {@link TransactionTemplate} で 1 つの取引にまとめる。本クラスに {@code @Transactional} は付けない
 * （各取引がコミットした結果を観測するため）。作った行は {@link #cleanUp()} で消す。</p>
 *
 * <p>AC-36（初回作成の競合）: 結合試験のスキーマは Entity から作る（{@code ddl-auto: create}）ので、本番の一意索引
 * {@code uq_ss_scope}（V9.070:17）が無い。本番と同じ条件で競合させるため、{@link #ensureProductionUniqueIndex()} で
 * 無ければ作る（第 3 陣で Entity に一意制約を宣言すれば何もしなくなる。design-0206 §1.3）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261217-0206 容量の契約への並行な増減は使用量を失わず、上限はロック後の値で判定する")
class StorageQuotaConcurrentDeltaIT extends AbstractMySqlIntegrationTest {

    /** 別の取引が先に握る加算（AC の「+100」）。 */
    private static final long HOLDER_BYTES = 100L;
    /** 試す取引の増減（AC の「50」）。 */
    private static final long DELTA_BYTES = 50L;
    private static final String SCOPE = "PERSONAL";
    private static final String REFERENCE_TYPE = "storage_quota_0206_it";

    @Autowired private StorageQuotaService quotaService;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;

    private final List<Long> planIds = new ArrayList<>();
    private long scopeId;
    private ExecutorService pool;

    @BeforeEach
    void setUp() {
        scopeId = 9_261_217_000_000L + ThreadLocalRandom.current().nextLong(1_000_000L);
        pool = Executors.newFixedThreadPool(3);
    }

    @AfterEach
    void cleanUp() {
        pool.shutdownNow();
        jdbc.update("DELETE l FROM storage_usage_logs l JOIN storage_subscriptions s ON s.id = l.subscription_id "
                + "WHERE s.scope_type = ? AND s.scope_id = ?", SCOPE, scopeId);
        jdbc.update("DELETE FROM storage_subscriptions WHERE scope_type = ? AND scope_id = ?", SCOPE, scopeId);
        for (Long planId : planIds) {
            jdbc.update("DELETE FROM storage_plans WHERE id = ?", planId);
        }
    }

    // ───────────────────────── 準備 ─────────────────────────

    /** 超過課金なし（ハードブロック）で基本容量 {@code includedBytes} のプラン。 */
    private long insertHardBlockPlan(long includedBytes) {
        long id = insert("INSERT INTO storage_plans (name, scope_level, included_bytes, max_bytes, price_monthly, "
                + "price_per_extra_gb, is_default, sort_order, created_at, updated_at) VALUES ('0206 並行増減', '" + SCOPE
                + "', " + includedBytes + ", NULL, 0, NULL, FALSE, 99, NOW(), NOW())");
        planIds.add(id);
        return id;
    }

    /** 契約を置く（プランは超過課金なし・基本容量 {@code includedBytes}）。 */
    private long prepare(long includedBytes, long usedBytes, int fileCount) {
        long planId = insertHardBlockPlan(includedBytes);
        return insert("INSERT INTO storage_subscriptions (scope_type, scope_id, plan_id, used_bytes, file_count, created_at, "
                + "updated_at) VALUES ('" + SCOPE + "', " + scopeId + ", " + planId + ", " + usedBytes + ", " + fileCount
                + ", NOW(), NOW())");
    }

    private long insert(String sql) {
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(c -> c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS), keys);
        return keys.getKey().longValue();
    }

    /** 契約行を別の取引で UPDATE して握り（未コミット）、release が来たらコミットする。 */
    private Future<?> holdUpdate(long subscriptionId, long deltaBytes, int deltaCount,
                                 CountDownLatch locked, CountDownLatch release) {
        return pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            jdbc.update("UPDATE storage_subscriptions SET used_bytes = used_bytes + ?, file_count = file_count + ? "
                    + "WHERE id = ?", deltaBytes, deltaCount, subscriptionId);
            locked.countDown();
            awaitRelease(release);
        }));
    }

    private static void awaitRelease(CountDownLatch release) {
        try {
            if (!release.await(60, TimeUnit.SECONDS)) {
                throw new IllegalStateException("解放待ちが時間切れ");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /**
     * 契約行を別の取引が +{@code holderBytes}（件数 {@code holderCount}）で握っている間に {@code contender} を 1 つの取引で走らせ、
     * 契約行のロック待ちに入ったのを観測してから解放する。{@code contender} の Future を返す（例外は呼び出し側で判定する）。
     */
    private Future<?> runWhileHeld(long subscriptionId, long holderBytes, int holderCount, Runnable contender)
            throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            Future<?> holder = holdUpdate(subscriptionId, holderBytes, holderCount, locked, release);
            assertThat(locked.await(30, TimeUnit.SECONDS)).as("契約行を先に握れた").isTrue();
            Future<?> attempt = pool.submit(() -> new TransactionTemplate(transactionManager)
                    .executeWithoutResult(s -> contender.run()));
            awaitSubscriptionLockWaits(1, attempt::isDone, subscriptionId);
            release.countDown();
            holder.get(60, TimeUnit.SECONDS);
            try {
                attempt.get(60, TimeUnit.SECONDS);
            } catch (ExecutionException ignored) {
                // 呼び出し側で Future から取り直して判定する
            }
            return attempt;
        } finally {
            release.countDown();
        }
    }

    private Map<String, Object> subscriptionRow() {
        return jdbc.queryForMap("SELECT id, plan_id, used_bytes, file_count FROM storage_subscriptions "
                + "WHERE scope_type = ? AND scope_id = ?", SCOPE, scopeId);
    }

    private long usedBytes() {
        return ((Number) subscriptionRow().get("used_bytes")).longValue();
    }

    private int fileCount() {
        return ((Number) subscriptionRow().get("file_count")).intValue();
    }

    private List<Map<String, Object>> logs() {
        return jdbc.queryForList("SELECT l.delta_bytes, l.after_bytes, l.reference_id, HEX(l.reference_uuid) AS ref_uuid, "
                + "l.action FROM storage_usage_logs l JOIN storage_subscriptions s ON s.id = l.subscription_id "
                + "WHERE s.scope_type = ? AND s.scope_id = ? ORDER BY l.id", SCOPE, scopeId);
    }

    private static String hex(UUID uuid) {
        return uuid.toString().replace("-", "").toUpperCase();
    }

    private void assertSingleLog(long delta, long after, Long referenceId, UUID referenceUuid) {
        List<Map<String, Object>> logs = logs();
        assertThat(logs).as("使用量ログは 1 行").hasSize(1);
        Map<String, Object> log = logs.get(0);
        assertThat(((Number) log.get("delta_bytes")).longValue()).as("delta_bytes").isEqualTo(delta);
        assertThat(((Number) log.get("after_bytes")).longValue()).as("after_bytes は最新の使用量から数える")
                .isEqualTo(after);
        if (referenceUuid == null) {
            assertThat(((Number) log.get("reference_id")).longValue()).isEqualTo(referenceId);
            assertThat(log.get("ref_uuid")).isNull();
        } else {
            assertThat(log.get("reference_id")).as("UUID 版は reference_id が NULL").isNull();
            assertThat(log.get("ref_uuid")).as("reference_uuid が一致").isEqualTo(hex(referenceUuid));
        }
    }

    private static Throwable causeOf(Future<?> attempt) {
        assertThat(attempt.isDone()).isTrue();
        try {
            attempt.get(1, TimeUnit.SECONDS);
            return null;
        } catch (ExecutionException e) {
            return e.getCause();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ───────────────────────── 試す操作 ─────────────────────────

    private void recordUpload(long bytes, long referenceId) {
        quotaService.recordUpload(StorageScopeType.PERSONAL, scopeId, bytes, StorageFeatureType.CMS, REFERENCE_TYPE,
                referenceId, null);
    }

    private void recordUuidUpload(long bytes, UUID referenceUuid) {
        quotaService.recordUuidUpload(StorageScopeType.PERSONAL, scopeId, bytes, StorageFeatureType.SCHEDULE_MEDIA,
                REFERENCE_TYPE, referenceUuid, null);
    }

    private void recordUploadWithinQuota(long bytes, long referenceId) {
        quotaService.recordUploadWithinQuota(StorageScopeType.PERSONAL, scopeId, bytes, StorageFeatureType.CMS,
                REFERENCE_TYPE, referenceId, null);
    }

    private void recordUuidUploadWithinQuota(long bytes, UUID referenceUuid) {
        quotaService.recordUuidUploadWithinQuota(StorageScopeType.PERSONAL, scopeId, bytes,
                StorageFeatureType.SCHEDULE_MEDIA, REFERENCE_TYPE, referenceUuid, null);
    }

    private void checkQuota(long bytes) {
        quotaService.checkQuota(StorageScopeType.PERSONAL, scopeId, bytes);
    }

    // ───────────────────────── AC-1〜5・41: 上限なしの増減が使用量を失わない ─────────────────────────

    @Test
    @DisplayName("AC-2 ★ 同じ取引で checkQuota(50) → 別の取引の +100 を待つ → recordUpload(50) でも、使用量 150・件数 2・ログの after=150")
    void AC2_checkQuotaで先に読んでもrecordUploadは最新の使用量に加算する() throws Exception {
        long subscriptionId = prepare(1_000_000L, 0L, 0);

        Future<?> attempt = runWhileHeld(subscriptionId, HOLDER_BYTES, 1, () -> {
            checkQuota(DELTA_BYTES);
            recordUpload(DELTA_BYTES, 2L);
        });

        assertThat(causeOf(attempt)).isNull();
        assertThat(usedBytes()).as("先にコミットされた +100 を失わない").isEqualTo(HOLDER_BYTES + DELTA_BYTES);
        assertThat(fileCount()).isEqualTo(2);
        assertSingleLog(DELTA_BYTES, HOLDER_BYTES + DELTA_BYTES, 2L, null);
    }

    @Test
    @DisplayName("AC-1 ★ 先読み無しの recordUpload(50) も、待機中にコミットされた +100 を失わない（150・件数 2・after=150）")
    void AC1_recordUploadは待機中にコミットされた加算を失わない() throws Exception {
        long subscriptionId = prepare(1_000_000L, 0L, 0);

        Future<?> attempt = runWhileHeld(subscriptionId, HOLDER_BYTES, 1, () -> recordUpload(DELTA_BYTES, 1L));

        assertThat(causeOf(attempt)).isNull();
        assertThat(usedBytes()).isEqualTo(HOLDER_BYTES + DELTA_BYTES);
        assertThat(fileCount()).isEqualTo(2);
        assertSingleLog(DELTA_BYTES, HOLDER_BYTES + DELTA_BYTES, 1L, null);
    }

    @Test
    @DisplayName("AC-3 ★ recordUuidUpload(50) も 150・件数 2。ログの reference_uuid が一致し reference_id は NULL")
    void AC3_recordUuidUploadは待機中にコミットされた加算を失わない() throws Exception {
        long subscriptionId = prepare(1_000_000L, 0L, 0);
        UUID ref = UUID.randomUUID();

        Future<?> attempt = runWhileHeld(subscriptionId, HOLDER_BYTES, 1, () -> recordUuidUpload(DELTA_BYTES, ref));

        assertThat(causeOf(attempt)).isNull();
        assertThat(usedBytes()).isEqualTo(HOLDER_BYTES + DELTA_BYTES);
        assertThat(fileCount()).isEqualTo(2);
        assertSingleLog(DELTA_BYTES, HOLDER_BYTES + DELTA_BYTES, null, ref);
    }

    @Test
    @DisplayName("AC-4 ★ used=300・count=3 で別の取引が +100（count+1）を握る間の recordDeletion(50) は、解放後 used=350・count=3・ログ delta=-50・after=350")
    void AC4_recordDeletionは待機中にコミットされた加算を失わない() throws Exception {
        long subscriptionId = prepare(1_000_000L, 300L, 3);

        Future<?> attempt = runWhileHeld(subscriptionId, HOLDER_BYTES, 1, () ->
                quotaService.recordDeletion(StorageScopeType.PERSONAL, scopeId, DELTA_BYTES, StorageFeatureType.CMS,
                        REFERENCE_TYPE, 4L, null));

        assertThat(causeOf(attempt)).isNull();
        assertThat(usedBytes()).isEqualTo(350L);
        assertThat(fileCount()).isEqualTo(3);
        assertSingleLog(-DELTA_BYTES, 350L, 4L, null);
    }

    @Test
    @DisplayName("AC-5 ★ used=30・count=2 で別の取引が「-20・count-1」を握る間の recordDeletion(20) は、解放後 used=0・count=0・ログ delta=-20・after=0")
    void AC5_減算どうしでも最新の使用量から引き0で止まる() throws Exception {
        long subscriptionId = prepare(1_000_000L, 30L, 2);

        Future<?> attempt = runWhileHeld(subscriptionId, -20L, -1, () ->
                quotaService.recordDeletion(StorageScopeType.PERSONAL, scopeId, 20L, StorageFeatureType.CMS,
                        REFERENCE_TYPE, 5L, null));

        assertThat(causeOf(attempt)).isNull();
        assertThat(usedBytes()).isZero();
        assertThat(fileCount()).isZero();
        assertSingleLog(-20L, 0L, 5L, null);
    }

    @Test
    @DisplayName("AC-41 recordUuidDeletion(50) も AC-4 と同じく used=350。ログ delta=-50、reference_uuid 一致・reference_id は NULL")
    void AC41_recordUuidDeletionは待機中にコミットされた加算を失わない() throws Exception {
        long subscriptionId = prepare(1_000_000L, 300L, 3);
        UUID ref = UUID.randomUUID();

        Future<?> attempt = runWhileHeld(subscriptionId, HOLDER_BYTES, 1, () ->
                quotaService.recordUuidDeletion(StorageScopeType.PERSONAL, scopeId, DELTA_BYTES,
                        StorageFeatureType.SCHEDULE_MEDIA, REFERENCE_TYPE, ref, null));

        assertThat(causeOf(attempt)).isNull();
        assertThat(usedBytes()).isEqualTo(350L);
        assertThat(fileCount()).isEqualTo(3);
        assertSingleLog(-DELTA_BYTES, 350L, null, ref);
    }

    // ───────────────────────── AC-6〜8・10: within-quota はロック後の値で判定する ─────────────────────────

    private void assertRejectedWithoutChange(Future<?> attempt, long expectedUsed) {
        assertThat(causeOf(attempt)).as("容量超過で拒否").isInstanceOf(StorageQuotaExceededException.class);
        assertThat(usedBytes()).isEqualTo(expectedUsed);
        assertThat(logs()).as("使用量ログは書かない").isEmpty();
    }

    @Test
    @DisplayName("AC-6 上限 120（超過課金なし）で +100 を握る間の単発 within-quota(50) は、解放後 StorageQuotaExceededException・used=100・ログ 0 行")
    void AC6_単発のwithinQuotaは最新の使用量で超過を拒否する() throws Exception {
        long subscriptionId = prepare(120L, 0L, 0);

        Future<?> attempt = runWhileHeld(subscriptionId, HOLDER_BYTES, 1, () -> recordUploadWithinQuota(DELTA_BYTES, 6L));

        assertRejectedWithoutChange(attempt, HOLDER_BYTES);
    }

    @Test
    @DisplayName("AC-7 上限 150 で +100 のコミットを待った単発 within-quota(50) は成功し used=150（ちょうど上限）")
    void AC7_単発のwithinQuotaはちょうど上限なら通す() throws Exception {
        long subscriptionId = prepare(150L, 0L, 0);

        Future<?> attempt = runWhileHeld(subscriptionId, HOLDER_BYTES, 1, () -> recordUploadWithinQuota(DELTA_BYTES, 7L));

        assertThat(causeOf(attempt)).isNull();
        assertThat(usedBytes()).isEqualTo(150L);
        assertThat(fileCount()).isEqualTo(2);
        assertSingleLog(DELTA_BYTES, 150L, 7L, null);
    }

    @Test
    @DisplayName("AC-8 上限 150 で +100 のコミットを待った単発 within-quota(51) は拒否され used=100")
    void AC8_単発のwithinQuotaは上限より1バイト多ければ拒否する() throws Exception {
        long subscriptionId = prepare(150L, 0L, 0);

        Future<?> attempt = runWhileHeld(subscriptionId, HOLDER_BYTES, 1, () -> recordUploadWithinQuota(51L, 8L));

        assertRejectedWithoutChange(attempt, HOLDER_BYTES);
    }

    @Test
    @DisplayName("AC-10 UUID 版の within-quota(50) も上限 120・+100 待ちで拒否され、ログ 0 行")
    void AC10_UUID版のwithinQuotaも最新の使用量で超過を拒否する() throws Exception {
        long subscriptionId = prepare(120L, 0L, 0);

        Future<?> attempt = runWhileHeld(subscriptionId, HOLDER_BYTES, 1, () ->
                recordUuidUploadWithinQuota(DELTA_BYTES, UUID.randomUUID()));

        assertRejectedWithoutChange(attempt, HOLDER_BYTES);
    }

    // ───────────────────────── AC-39a〜d: 先読みしたうえでの within-quota ─────────────────────────

    @Test
    @DisplayName("AC-39a 同じ取引で checkQuota(50) が成功 → +100 を待つ → 単発 within-quota(50)。上限 120 なら拒否、used=100・ログ 0 行")
    void AC39a_先読みしたうえでの単発withinQuotaも最新の使用量で拒否する() throws Exception {
        long subscriptionId = prepare(120L, 0L, 0);

        Future<?> attempt = runWhileHeld(subscriptionId, HOLDER_BYTES, 1, () -> {
            checkQuota(DELTA_BYTES);
            recordUploadWithinQuota(DELTA_BYTES, 391L);
        });

        assertRejectedWithoutChange(attempt, HOLDER_BYTES);
    }

    @Test
    @DisplayName("AC-39b AC-39a と同じ条件で UUID 版の within-quota も拒否、used=100・ログ 0 行")
    void AC39b_先読みしたうえでのUUID版withinQuotaも最新の使用量で拒否する() throws Exception {
        long subscriptionId = prepare(120L, 0L, 0);

        Future<?> attempt = runWhileHeld(subscriptionId, HOLDER_BYTES, 1, () -> {
            checkQuota(DELTA_BYTES);
            recordUuidUploadWithinQuota(DELTA_BYTES, UUID.randomUUID());
        });

        assertRejectedWithoutChange(attempt, HOLDER_BYTES);
    }

    @Test
    @DisplayName("AC-39c ★ AC-39a と同じ条件で既存の一括 API（2 件・計 50）も、合計が上限を超えるので拒否、used=100・ログ 0 行")
    void AC39c_先読みしたうえでの一括withinQuotaも最新の合計で拒否する() throws Exception {
        long subscriptionId = prepare(120L, 0L, 0);

        Future<?> attempt = runWhileHeld(subscriptionId, HOLDER_BYTES, 1, () -> {
            checkQuota(DELTA_BYTES);
            quotaService.recordUploadsWithinQuota(StorageScopeType.PERSONAL, scopeId,
                    List.of(new StorageQuotaService.UploadUsage(392L, 20L),
                            new StorageQuotaService.UploadUsage(393L, 30L)),
                    StorageFeatureType.CMS, REFERENCE_TYPE, null);
        });

        assertRejectedWithoutChange(attempt, HOLDER_BYTES);
    }

    /** AC-39d で回す within-quota の 3 つの入口。 */
    enum WithinQuotaEntry { SINGLE, UUID, BULK }

    @ParameterizedTest(name = "AC-39d {0}")
    @EnumSource(WithinQuotaEntry.class)
    @DisplayName("AC-39d 先読みしたうえでも、上限 150 に +100 がコミット済みなら within-quota(50) は成功し used=150・件数 2")
    void AC39d_先読みしたうえでもちょうど上限なら通す(WithinQuotaEntry entry) throws Exception {
        long subscriptionId = prepare(150L, 0L, 0);

        Future<?> attempt = runWhileHeld(subscriptionId, HOLDER_BYTES, 1, () -> {
            checkQuota(DELTA_BYTES);
            switch (entry) {
                case SINGLE -> recordUploadWithinQuota(DELTA_BYTES, 394L);
                case UUID -> recordUuidUploadWithinQuota(DELTA_BYTES, java.util.UUID.randomUUID());
                case BULK -> quotaService.recordUploadsWithinQuota(StorageScopeType.PERSONAL, scopeId,
                        List.of(new StorageQuotaService.UploadUsage(395L, DELTA_BYTES)),
                        StorageFeatureType.CMS, REFERENCE_TYPE, null);
            }
        });

        assertThat(causeOf(attempt)).isNull();
        assertThat(usedBytes()).isEqualTo(150L);
        assertThat(fileCount()).isEqualTo(2);
        assertThat(logs()).hasSize(1);
        assertThat(((Number) logs().get(0).get("after_bytes")).longValue()).isEqualTo(150L);
    }

    // ───────────────────────── AC-36a・b: 契約の無いスコープへの同時の初回加算 ─────────────────────────

    /**
     * 本番の一意索引 {@code uq_ss_scope (scope_type, scope_id)}（V9.070:17）がテストのスキーマに無ければ作る。
     * Entity に一意制約が宣言されれば（第 3 陣）、{@code ddl-auto: create} が作るので何もしない。
     */
    private void ensureProductionUniqueIndex() {
        Integer uniqueIndexes = jdbc.queryForObject("SELECT COUNT(*) FROM ("
                + "SELECT INDEX_NAME FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() "
                + "AND TABLE_NAME = 'storage_subscriptions' AND NON_UNIQUE = 0 GROUP BY INDEX_NAME "
                + "HAVING GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) = 'scope_type,scope_id') u", Integer.class);
        if (uniqueIndexes == null || uniqueIndexes == 0) {
            jdbc.execute("ALTER TABLE storage_subscriptions ADD UNIQUE KEY uq_ss_scope (scope_type, scope_id)");
        }
    }

    /** 自動作成が既定プランを引けるように、個人の既定プランを用意する（本番は V9.069 のシード。他の IT と同じく残す）。 */
    private void ensureDefaultPersonalPlan() {
        Integer defaults = jdbc.queryForObject("SELECT COUNT(*) FROM storage_plans WHERE scope_level = ? "
                + "AND is_default = TRUE AND deleted_at IS NULL", Integer.class, SCOPE);
        if (defaults == null || defaults == 0) {
            insert("INSERT INTO storage_plans (name, scope_level, included_bytes, max_bytes, price_monthly, "
                    + "price_per_extra_gb, is_default, sort_order, created_at, updated_at) VALUES ('フリー（個人）', '"
                    + SCOPE + "', 1073741824, 1073741824, 0, NULL, TRUE, 1, NOW(), NOW())");
        }
    }

    /**
     * 契約の無いスコープに、別の取引（初回作成の競合相手の代わり）が契約行を INSERT して握り（未コミット）、その間に
     * 2 つの取引が存在確認を通って自動作成の INSERT で一意キーの待ちに入ったことを観測してから解放する。
     * 握る行は {@code planId} のプラン（使用量 0・件数 0）。2 つの取引の Future を返す。
     */
    private List<Future<?>> raceFirstUploads(long planId) throws Exception {
        ensureProductionUniqueIndex();
        ensureDefaultPersonalPlan();
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            Future<?> holder = pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
                jdbc.update("INSERT INTO storage_subscriptions (scope_type, scope_id, plan_id, used_bytes, file_count, "
                        + "created_at, updated_at) VALUES (?, ?, ?, 0, 0, NOW(), NOW())", SCOPE, scopeId, planId);
                locked.countDown();
                awaitRelease(release);
            }));
            assertThat(locked.await(30, TimeUnit.SECONDS)).as("契約行を先に INSERT して握れた").isTrue();
            Future<?> first = pool.submit(() -> quotaService.recordUploadsWithinQuota(StorageScopeType.PERSONAL, scopeId,
                    List.of(new StorageQuotaService.UploadUsage(361L, HOLDER_BYTES)), StorageFeatureType.CMS,
                    REFERENCE_TYPE, null));
            Future<?> second = pool.submit(() -> quotaService.recordUploadsWithinQuota(StorageScopeType.PERSONAL,
                    scopeId, List.of(new StorageQuotaService.UploadUsage(362L, DELTA_BYTES)), StorageFeatureType.CMS,
                    REFERENCE_TYPE, null));
            awaitSubscriptionLockWaits(2, () -> first.isDone() || second.isDone());
            release.countDown();
            holder.get(60, TimeUnit.SECONDS);
            for (Future<?> f : List.of(first, second)) {
                try {
                    f.get(60, TimeUnit.SECONDS);
                } catch (ExecutionException ignored) {
                    // 呼び出し側で判定する
                }
            }
            return List.of(first, second);
        } finally {
            release.countDown();
        }
    }

    private int subscriptionRows() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM storage_subscriptions WHERE scope_type = ? AND scope_id = ?",
                Integer.class, SCOPE, scopeId);
    }

    @Test
    @DisplayName("AC-36a ★ 契約 0 件のスコープに 2 つの取引が同時に初回加算（+100・+50）しても両方成功し、契約 1 行・used=150・count=2・ログ 2 行")
    void AC36a_契約の無いスコープへの同時の初回加算は両方とも成功する() throws Exception {
        long planId = insertHardBlockPlan(1_000_000L);

        List<Future<?>> attempts = raceFirstUploads(planId);

        assertThat(causeOf(attempts.get(0))).as("+100 の取引").isNull();
        assertThat(causeOf(attempts.get(1))).as("+50 の取引").isNull();
        assertThat(subscriptionRows()).as("契約は 1 行").isEqualTo(1);
        assertThat(usedBytes()).isEqualTo(HOLDER_BYTES + DELTA_BYTES);
        assertThat(fileCount()).isEqualTo(2);
        assertThat(logs()).hasSize(2);
    }

    @Test
    @DisplayName("AC-36b AC-36a と同じ条件で上限 120 なら片方だけ成功し、もう片方は StorageQuotaExceededException（一意制約違反・UnexpectedRollback を漏らさない）")
    void AC36b_同時の初回加算で上限を超える側だけが容量超過になる() throws Exception {
        long planId = insertHardBlockPlan(120L);

        List<Future<?>> attempts = raceFirstUploads(planId);

        List<Throwable> causes = new ArrayList<>();
        for (Future<?> attempt : attempts) {
            Throwable cause = causeOf(attempt);
            if (cause != null) {
                causes.add(cause);
            }
        }
        assertThat(causes).as("失敗は片方だけ").hasSize(1);
        assertThat(causes.get(0))
                .isNotInstanceOf(DataIntegrityViolationException.class)
                .isNotInstanceOf(UnexpectedRollbackException.class)
                .isInstanceOf(StorageQuotaExceededException.class);
        assertThat(subscriptionRows()).isEqualTo(1);
        assertThat(usedBytes()).as("成功した側の加算だけ").isIn(HOLDER_BYTES, DELTA_BYTES);
        assertThat(fileCount()).isEqualTo(1);
        assertThat(logs()).hasSize(1);
    }

    // ───────────────────────── 観測 ─────────────────────────

    /**
     * 契約表の行ロック待ちが {@code expected} 本になるまで待つ（{@link StorageQuotaConcurrentUploadIT} と同じ観測方法）。
     * 待ちに入る前に試す取引が終わったら、競合を再現できていないので失敗にする。
     */
    private void awaitSubscriptionLockWaits(int expected, BooleanSupplier contenderDone, Object... touchIds)
            throws SQLException {
        String sql = "SELECT COUNT(DISTINCT w.REQUESTING_ENGINE_TRANSACTION_ID) FROM performance_schema.data_lock_waits w "
                + "JOIN performance_schema.data_locks l "
                + "ON l.ENGINE = w.ENGINE AND l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID "
                + "WHERE l.OBJECT_SCHEMA = DATABASE() AND l.LOCK_TYPE = 'RECORD' "
                + "AND l.OBJECT_NAME = 'storage_subscriptions'";
        try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             PreparedStatement statement = root.prepareStatement(sql)) {
            await("契約行のロック待ちが " + expected + " 本になる")
                    .atMost(Duration.ofSeconds(30))
                    .pollInterval(Duration.ofMillis(50))
                    .failFast("ロック待ちに入る前に試す取引が終わった（競合を再現できていない）", contenderDone::getAsBoolean)
                    .until(() -> {
                        if (touchIds.length > 0) {
                            LockDataPageResidency.touch(root, "storage_subscriptions", touchIds);
                        }
                        try (ResultSet rs = statement.executeQuery()) {
                            return rs.next() && rs.getInt(1) >= expected;
                        }
                    });
        }
    }
}
