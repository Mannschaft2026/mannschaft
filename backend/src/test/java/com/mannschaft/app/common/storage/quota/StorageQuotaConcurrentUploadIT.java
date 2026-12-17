package com.mannschaft.app.common.storage.quota;

import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.LockDataPageResidency;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * CMP-261207-0834 再検分 P1: 既存の容量の契約へ 2 つの取引が並行して加算しても、使用量を失わず、上限の判定も
 * 最新の使用量で行うこと（実 MySQL）。
 *
 * <p>{@link StorageQuotaService#recordUploadsWithinQuota} が契約をロック前に読み込むと、その Entity が永続化コンテキストに
 * 載り、後続の {@code findForUpdate} はロックを取っても同じ管理対象インスタンス（ロック前の古い使用量）を返す。
 * 契約に {@code @Version} は無いので、待機中に他の取引がコミットした加算を上書きで失い、上限の判定も古い使用量で行う。</p>
 *
 * <p>偶然の通過を避けるため、先に別の取引で契約行を UPDATE して握り（使用量 +{@value #HOLDER_BYTES}・未コミット）、
 * 加算する取引が契約行のロック待ちに入ったのを {@code performance_schema.data_lock_waits} で観測してから解放する。
 * 古い実装では加算する取引はロック待ちの前に使用量 0 の契約を読んでいる。本クラスに {@code @Transactional} は
 * 付けない（各取引がコミットした結果を観測するため）。作った行は {@link #cleanUp()} で消す。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261207-0834 再検分 P1 容量の契約への並行加算は使用量を失わない")
class StorageQuotaConcurrentUploadIT extends AbstractMySqlIntegrationTest {

    private static final long HOLDER_BYTES = 100L;
    private static final long UPLOAD_BYTES = 50L;

    @Autowired private StorageQuotaService quotaService;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;

    private Long planId;
    private Long subscriptionId;

    @AfterEach
    void cleanUp() {
        if (subscriptionId != null) {
            jdbc.update("DELETE FROM storage_usage_logs WHERE subscription_id = ?", subscriptionId);
            jdbc.update("DELETE FROM storage_subscriptions WHERE id = ?", subscriptionId);
        }
        if (planId != null) {
            jdbc.update("DELETE FROM storage_plans WHERE id = ?", planId);
        }
    }

    /** 超過課金なし（ハードブロック）で基本容量 {@code includedBytes} のプランと、使用量 0 の個人の契約を置く。 */
    private long prepare(long includedBytes) {
        planId = insert("INSERT INTO storage_plans (name, scope_level, included_bytes, max_bytes, price_monthly, "
                + "price_per_extra_gb, is_default, sort_order, created_at, updated_at) VALUES ('0834 並行加算', 'PERSONAL', "
                + includedBytes + ", NULL, 0, NULL, FALSE, 99, NOW(), NOW())");
        long scopeId = 9_261_207_000L + ThreadLocalRandom.current().nextLong(1_000_000L);
        subscriptionId = insert("INSERT INTO storage_subscriptions (scope_type, scope_id, plan_id, used_bytes, file_count, created_at, "
                + "updated_at) VALUES ('PERSONAL', " + scopeId + ", " + planId + ", 0, 0, NOW(), NOW())");
        return scopeId;
    }

    private Long insert(String sql) {
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(c -> c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS), keys);
        return keys.getKey().longValue();
    }

    /** 契約行を別の取引で UPDATE して握り（未コミット）、release が来たらコミットする。 */
    private Future<?> holdSubscription(ExecutorService pool, CountDownLatch locked, CountDownLatch release) {
        return pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            jdbc.update("UPDATE storage_subscriptions SET used_bytes = used_bytes + ?, file_count = file_count + 1 "
                    + "WHERE id = ?", HOLDER_BYTES, subscriptionId);
            locked.countDown();
            try {
                if (!release.await(60, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("解放待ちが時間切れ");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }));
    }

    /** 握った契約行を、加算する取引が待っている状態にしてから解放し、加算の結果を返す。 */
    private Future<?> uploadWhileHeld(ExecutorService pool, long scopeId) throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            Future<?> holder = holdSubscription(pool, locked, release);
            assertThat(locked.await(30, TimeUnit.SECONDS)).as("契約行を先に握れた").isTrue();
            Future<?> upload = pool.submit(() -> quotaService.recordUploadsWithinQuota(StorageScopeType.PERSONAL,
                    scopeId, List.of(new StorageQuotaService.UploadUsage(1L, UPLOAD_BYTES)), StorageFeatureType.CMS,
                    "blog_media_uploads", null));
            awaitSubscriptionLockWait(upload);
            release.countDown();
            holder.get(60, TimeUnit.SECONDS);
            try {
                upload.get(60, TimeUnit.SECONDS);
            } catch (ExecutionException ignored) {
                // 呼び出し側で Future から取り直して判定する
            }
            return upload;
        } finally {
            release.countDown();
        }
    }

    private long usedBytes() {
        return jdbc.queryForObject("SELECT used_bytes FROM storage_subscriptions WHERE id = ?", Long.class,
                subscriptionId);
    }

    @Test
    @DisplayName("待機中に他の取引がコミットした加算を上書きしない（100 + 50 = 150、ファイル数 2）")
    void 並行する加算を失わない() throws Exception {
        long scopeId = prepare(1_000_000L);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> upload = uploadWhileHeld(pool, scopeId);
            upload.get(1, TimeUnit.SECONDS);
            assertThat(usedBytes()).as("先にコミットした加算を失わない").isEqualTo(HOLDER_BYTES + UPLOAD_BYTES);
            assertThat(jdbc.queryForObject("SELECT file_count FROM storage_subscriptions WHERE id = ?", Integer.class,
                    subscriptionId)).isEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT after_bytes FROM storage_usage_logs WHERE subscription_id = ?",
                    Long.class, subscriptionId)).as("ログの加算後の値も最新の使用量から数える")
                    .isEqualTo(HOLDER_BYTES + UPLOAD_BYTES);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("上限の判定は待機中にコミットされた使用量で行う（上限 120 に 100 がコミット済みなら 50 は超過で拒否し、使用量は 100 のまま）")
    void 上限の判定は最新の使用量で行う() throws Exception {
        long scopeId = prepare(120L);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> upload = uploadWhileHeld(pool, scopeId);
            assertThatThrownBy(() -> upload.get(1, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(StorageQuotaExceededException.class);
            assertThat(usedBytes()).isEqualTo(HOLDER_BYTES);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM storage_usage_logs WHERE subscription_id = ?",
                    Long.class, subscriptionId)).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    /** 加算する取引が契約行のロック待ちに入るまで待つ（ReceiptApproveConcurrencyIT と同じ観測方法）。 */
    private void awaitSubscriptionLockWait(Future<?> contender) throws SQLException {
        String sql = "SELECT COUNT(DISTINCT w.REQUESTING_ENGINE_TRANSACTION_ID) FROM performance_schema.data_lock_waits w "
                + "JOIN performance_schema.data_locks l "
                + "ON l.ENGINE = w.ENGINE AND l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID "
                + "WHERE l.OBJECT_SCHEMA = DATABASE() AND l.LOCK_TYPE = 'RECORD' "
                + "AND l.OBJECT_NAME = 'storage_subscriptions'";
        try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             PreparedStatement statement = root.prepareStatement(sql)) {
            await("契約行のロック待ちが 1 本になる")
                    .atMost(Duration.ofSeconds(30))
                    .pollInterval(Duration.ofMillis(50))
                    .failFast("ロック待ちに入る前に加算が終わった（競合を再現できていない）", contender::isDone)
                    .until(() -> {
                        LockDataPageResidency.touch(root, "storage_subscriptions", subscriptionId);
                        try (ResultSet rs = statement.executeQuery()) {
                            return rs.next() && rs.getInt(1) >= 1;
                        }
                    });
        }
    }
}
