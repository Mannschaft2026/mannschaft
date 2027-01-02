package com.mannschaft.app.support.test;

import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import jakarta.persistence.EntityManager;
import org.awaitility.Awaitility;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/** CMP-261004-1821: 実業務SQLの直前で保持し、別接続の削除が共通行を待つことを実MySQLで確かめる。 */
public final class ScopeLifecycleRaceTestSupport {

    private ScopeLifecycleRaceTestSupport() {
    }

    /** 前製品には表が無い。製品導入後も、この試験が作ったスコープの行だけを片付ける。呼出元TX必須。 */
    public static void deleteOwnedLockIfPresent(EntityManager em, String kind, Long id) {
        long tables = ((Number) em.createNativeQuery("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema = DATABASE() AND table_name = 'scope_lifecycle_locks'
                """).getSingleResult()).longValue();
        if (tables != 0) {
            em.createNativeQuery("DELETE FROM scope_lifecycle_locks WHERE scope_kind = :kind AND scope_id = :id")
                    .setParameter("kind", kind).setParameter("id", id).executeUpdate();
        }
    }

    /**
     * 実Beanの業務をTX内のDML直前で止め、実削除Serviceが同じスコープの共通ロックで待つことを確認する。
     * 固定sleepやFuture未完了だけを待機の根拠にせず、削除接続自身のInnoDB RECORD待ちを観測する。
     */
    public static <T> T businessBeforeDeletion(
            ExecutorService executor, PlatformTransactionManager manager, EntityManager em,
            Predicate<String> businessDml, Supplier<T> business, Runnable delete) throws Exception {
        CountDownLatch reachedDml = new CountDownLatch(1);
        CountDownLatch releaseBusiness = new CountDownLatch(1);
        AtomicBoolean held = new AtomicBoolean();
        AtomicLong deletionConnection = new AtomicLong();
        CompletableFuture<T> operation = CompletableFuture.supplyAsync(() -> {
            try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                if (businessDml.test(sql.toLowerCase(Locale.ROOT)) && held.compareAndSet(false, true)) {
                    reachedDml.countDown();
                    await(releaseBusiness, "業務の解放");
                }
            })) {
                return business.get();
            }
        }, executor);
        CompletableFuture<Void> deletion = null;
        try {
            Awaitility.await("業務が実DML直前に到達する")
                    .atMost(Duration.ofSeconds(20)).until(() -> reachedDml.getCount() == 0 || operation.isDone());
            if (operation.isDone()) {
                operation.get(1, TimeUnit.SECONDS);
                throw new AssertionError("業務DMLの保持点を通っていません");
            }
            deletion = CompletableFuture.runAsync(() -> new TransactionTemplate(manager).executeWithoutResult(status -> {
                deletionConnection.set(((Number) em.createNativeQuery("SELECT CONNECTION_ID()")
                        .getSingleResult()).longValue());
                delete.run();
            }), executor);
            CompletableFuture<Void> pendingDeletion = deletion;
            Awaitility.await("削除接続がscope_lifecycle_locksの実行ロックを待つ")
                    .atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(50)).until(() -> {
                        if (pendingDeletion.isDone()) {
                            return true;
                        }
                        long connection = deletionConnection.get();
                        if (connection == 0L) {
                            return false;
                        }
                        Long waits = new TransactionTemplate(manager).execute(status -> ((Number) em.createNativeQuery("""
                                SELECT COUNT(*) FROM performance_schema.data_lock_waits w
                                JOIN performance_schema.data_locks l
                                  ON l.ENGINE = w.ENGINE AND l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID
                                JOIN performance_schema.threads t ON t.THREAD_ID = w.REQUESTING_THREAD_ID
                                WHERE l.OBJECT_SCHEMA = DATABASE() AND l.OBJECT_NAME = 'scope_lifecycle_locks'
                                  AND l.LOCK_TYPE = 'RECORD' AND t.PROCESSLIST_ID = :connection
                                """).setParameter("connection", connection).getSingleResult()).longValue());
                        return waits != null && waits > 0;
                    });
            if (pendingDeletion.isDone()) {
                pendingDeletion.get(1, TimeUnit.SECONDS);
                throw new AssertionError("業務TX終了前に削除がcommitしました");
            }
        } finally {
            releaseBusiness.countDown();
            try {
                operation.get(20, TimeUnit.SECONDS);
            } finally {
                if (deletion != null) deletion.get(20, TimeUnit.SECONDS);
            }
        }
        return operation.get(1, TimeUnit.SECONDS);
    }

    private static void await(CountDownLatch latch, String label) {
        try {
            assertThat(latch.await(30, TimeUnit.SECONDS)).as(label).isTrue();
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(label, failure);
        }
    }
}
