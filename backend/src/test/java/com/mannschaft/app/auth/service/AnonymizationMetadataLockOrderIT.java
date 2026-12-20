package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.ParentalConsentLinkStatus;
import com.mannschaft.app.auth.entity.ParentalConsentLinkEntity;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.ParentalConsentLinkRepository;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** 匿名化する各入口が、対象ユーザー行より先にメール照合状態をロックすることを実 MySQL で確認する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class AnonymizationMetadataLockOrderIT extends AbstractMySqlIntegrationTest {

    @Autowired private UserService userService;
    @Autowired private ParentalConsentCleanupBatchService cleanup;
    @Autowired private UserRepository users;
    @Autowired private ParentalConsentLinkRepository links;
    @Autowired private AuthTokenService tokens;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private EntityManager entityManager;

    private Long fixtureUserId;

    @AfterEach
    void removeOwnFixture() {
        if (fixtureUserId != null) {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                jdbc.update("DELETE FROM parental_consent_links WHERE child_user_id = ?", fixtureUserId);
                jdbc.update("DELETE FROM users WHERE id = ?", fixtureUserId);
            });
        }
    }

    @Test
    void withdrawalWaitsForMetadataBeforeTakingUserLock() throws Exception {
        fixtureUserId = new TransactionTemplate(transactionManager).execute(status ->
                newUser(UserEntity.UserStatus.ACTIVE, "1990-01-22"));
        assertMetadataBeforeUser(fixtureUserId, () -> userService.withdrawUser(fixtureUserId));
    }

    @Test
    void consentCleanupWaitsForMetadataBeforeTakingUserLock() throws Exception {
        fixtureUserId = new TransactionTemplate(transactionManager).execute(status -> {
            Long child = newUser(UserEntity.UserStatus.PENDING_PARENTAL_CONSENT, "2016-01-22");
            links.saveAndFlush(ParentalConsentLinkEntity.builder()
                    .childUserId(child)
                    .parentEmail(UUID.randomUUID() + "@example.test")
                    .tokenHash(tokens.hashToken(UUID.randomUUID().toString()))
                    .status(ParentalConsentLinkStatus.PENDING)
                    .expiresAt(LocalDateTime.now().minusDays(1))
                    .build());
            return child;
        });
        assertMetadataBeforeUser(fixtureUserId, cleanup::execute);
    }

    private Long newUser(UserEntity.UserStatus status, String birthDate) {
        return users.saveAndFlush(UserEntity.builder()
                .email(UUID.randomUUID() + "@example.test")
                .lastName("合成").firstName("試験").displayName("合成試験")
                .birthDate(birthDate)
                .locale("ja").timezone("Asia/Tokyo").isSearchable(false).status(status)
                .build()).getId();
    }

    private void assertMetadataBeforeUser(Long userId, Runnable action) throws Exception {
        var pool = Executors.newSingleThreadExecutor();
        try (Connection holder = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
             Connection observer = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())) {
            holder.setAutoCommit(false);
            observer.setAutoCommit(false);
            long holderConnectionId;
            try (var statement = holder.createStatement(); var row = statement.executeQuery("SELECT CONNECTION_ID()")) {
                assertThat(row.next()).isTrue();
                holderConnectionId = row.getLong(1);
            }
            try (var lock = holder.prepareStatement(
                    "SELECT singleton_key FROM user_email_key_metadata WHERE singleton_key = 1 FOR UPDATE");
                 var rows = lock.executeQuery()) {
                assertThat(rows.next()).as("状態行の存在").isTrue();
            }

            var workerConnectionId = new CompletableFuture<Long>();
            var worker = pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                workerConnectionId.complete(jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class));
                action.run();
                entityManager.flush();
                status.setRollbackOnly();
            }));

            try {
                long waitingConnectionId = workerConnectionId.get(20, TimeUnit.SECONDS);
                await().atMost(Duration.ofSeconds(30)).until(() -> {
                    if (worker.isDone()) {
                        worker.get();
                        throw new AssertionError("状態行の待機前に処理が完了しました");
                    }
                    Long waits = jdbc.queryForObject("""
                            SELECT COUNT(*)
                            FROM performance_schema.data_lock_waits w
                            JOIN performance_schema.data_locks l ON l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID
                            JOIN performance_schema.threads requester ON requester.THREAD_ID = w.REQUESTING_THREAD_ID
                            JOIN performance_schema.threads blocker ON blocker.THREAD_ID = w.BLOCKING_THREAD_ID
                            WHERE l.OBJECT_SCHEMA = DATABASE() AND l.OBJECT_NAME = 'user_email_key_metadata'
                              AND requester.PROCESSLIST_ID = ? AND blocker.PROCESSLIST_ID = ?
                            """, Long.class, waitingConnectionId, holderConnectionId);
                    return waits != null && waits > 0;
                });
                try (var probe = observer.prepareStatement("SELECT id FROM users WHERE id = ? FOR UPDATE NOWAIT")) {
                    probe.setLong(1, userId);
                    try (var rows = probe.executeQuery()) {
                        assertThat(rows.next()).as("対象利用者行の存在").isTrue();
                    }
                } catch (SQLException failure) {
                    if (failure.getErrorCode() == 3572) {
                        throw new AssertionError("状態行を待つ前に利用者行がロックされています", failure);
                    }
                    throw failure;
                } finally {
                    observer.rollback();
                }
            } finally {
                holder.rollback();
                worker.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
            assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        }
    }
}
