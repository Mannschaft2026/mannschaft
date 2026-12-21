package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.BillingPriceBandVersionEntity;
import com.mannschaft.app.billing.BillingPriceBandVersionRepository;
import com.mannschaft.app.billing.BillingPriceCreationSource;
import com.mannschaft.app.billing.BillingPriceVersionEntity;
import com.mannschaft.app.billing.BillingPriceVersionRepository;
import com.mannschaft.app.billing.BillingPriceVersionStatus;
import com.mannschaft.app.billing.BillingProductKind;
import com.mannschaft.app.billing.BillingTaxBehavior;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.api.dto.PriceRevisionResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.GlobalExceptionHandler;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** 同じ版の同じ世代を確定する実 MySQL の競合。 */
class PriceRevisionActivationConcurrencyIT extends AbstractMySqlIntegrationTest {
    private static final long TIMEOUT = 20;
    private final String productKey = "IT-ACT-" + UUID.randomUUID().toString().substring(0, 8);
    @Autowired private PriceRevisionActivationService service;
    @Autowired private BillingPriceVersionRepository versions;
    @Autowired private BillingPriceBandVersionRepository bands;
    @Autowired private TransactionTemplate transaction;
    @Autowired private JdbcTemplate jdbc;
    @PersistenceContext private EntityManager entityManager;

    @AfterEach
    void cleanup() {
        transaction.executeWithoutResult(tx -> {
            entityManager.createNativeQuery("DELETE FROM billing_price_band_versions WHERE product_key = :key")
                    .setParameter("key", productKey).executeUpdate();
            entityManager.createNativeQuery("DELETE FROM billing_price_versions WHERE product_key = :key")
                    .setParameter("key", productKey).executeUpdate();
        });
    }

    @Test
    @DisplayName("同じ版とlockVersionの並行確定は一度だけ反映される")
    void sameVersionConcurrentActivation() throws Exception {
        Instant from = Instant.now().plusSeconds(3600).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        UUID id = transaction.execute(tx -> {
            var version = BillingPriceVersionEntity.builder()
                    .productKind(BillingProductKind.PLAN).productKey(productKey).scopeKind(EntitlementScopeKind.USER)
                    .catalogRevision("activation-concurrency").revisionNo(1L).status(BillingPriceVersionStatus.READY)
                    .effectiveFrom(from).creationSource(BillingPriceCreationSource.SYSTEM_BACKFILL).build();
            entityManager.persist(version);
            entityManager.flush();
            entityManager.persist(BillingPriceBandVersionEntity.builder()
                    .productKind(BillingProductKind.PLAN).productKey(productKey).scopeKind(EntitlementScopeKind.USER)
                    .bandNo(1).minMembers(1).priceVersionId(version.getId()).currency("JPY")
                    .inputAmount(1100L).taxBehavior(BillingTaxBehavior.INCLUSIVE).taxCodeSnapshot("txcd_10000000")
                    .taxMasterSnapshot("{}").amountExcludingTax(1000L).taxAmount(100L).taxRateBasisPoints(1000)
                    .taxNameSnapshot("消費税").includedInPrice(true).amountIncludingTax(1100L)
                    .effectiveFrom(from).status(BillingPriceVersionStatus.READY)
                    .creationSource(BillingPriceCreationSource.SYSTEM_BACKFILL).build());
            return version.getId();
        });
        long lockVersion = versions.findById(id).orElseThrow().getLockVersion();
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(3);
        try {
            Future<?> locker = pool.submit(() -> transaction.executeWithoutResult(tx -> {
                versions.findAllForUpdate(BillingProductKind.PLAN, productKey, EntitlementScopeKind.USER);
                locked.countDown();
                try {
                    if (!release.await(TIMEOUT, TimeUnit.SECONDS)) throw new AssertionError("行ロック解放待ちがタイムアウト");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            }));
            assertThat(locked.await(TIMEOUT, TimeUnit.SECONDS)).isTrue();
            Callable<Object> activate = () -> {
                try { return service.activate(id, lockVersion, 1L); }
                catch (RuntimeException e) { return e; }
            };
            Future<Object> first = pool.submit(activate);
            Future<Object> second = pool.submit(activate);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT);
            int waits = 0;
            while (System.nanoTime() < deadline) {
                waits = jdbc.queryForObject("SELECT COUNT(*) FROM performance_schema.data_lock_waits w "
                        + "JOIN performance_schema.data_locks l ON w.REQUESTING_ENGINE_LOCK_ID = l.ENGINE_LOCK_ID "
                        + "WHERE l.OBJECT_SCHEMA = DATABASE() AND l.OBJECT_NAME IN "
                        + "('billing_price_versions', 'billing_price_band_versions')", Integer.class);
                if (waits >= 2) break;
                Thread.sleep(25);
            }
            assertThat(waits).as("2本とも価格行のロック待ちに到達").isGreaterThanOrEqualTo(2);
            release.countDown();
            locker.get(TIMEOUT, TimeUnit.SECONDS);
            List<Object> outcomes = List.of(first.get(TIMEOUT, TimeUnit.SECONDS), second.get(TIMEOUT, TimeUnit.SECONDS));
            assertThat(outcomes.stream().filter(PriceRevisionResponse.class::isInstance).count()).isEqualTo(1);
            Object failure = outcomes.stream().filter(RuntimeException.class::isInstance).findFirst().orElseThrow();
            if (failure instanceof BusinessException business) {
                assertThat(GlobalExceptionHandler.resolveStatus(business.getErrorCode())).isEqualTo(HttpStatus.CONFLICT);
            } else {
                assertThat(failure).isInstanceOf(ObjectOptimisticLockingFailureException.class);
            }
            var saved = versions.findById(id).orElseThrow();
            assertThat(saved.getStatus()).isEqualTo(BillingPriceVersionStatus.SCHEDULED);
            assertThat(saved.getLockVersion()).isEqualTo(lockVersion + 1);
            assertThat(saved.getEffectiveFrom()).isEqualTo(from);
            assertThat(saved.getEffectiveUntil()).isNull();
            var savedBands = transaction.execute(tx -> bands.findAllByPriceVersionIdForUpdate(id));
            assertThat(savedBands).hasSize(1);
            assertThat(savedBands.get(0).getStatus()).isEqualTo(BillingPriceVersionStatus.SCHEDULED);
            assertThat(savedBands.get(0).getEffectiveFrom()).isEqualTo(from);
            assertThat(savedBands.get(0).getEffectiveUntil()).isNull();
        } finally {
            release.countDown();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(TIMEOUT, TimeUnit.SECONDS)).isTrue();
        }
    }
}
