package com.mannschaft.app.gdpr.service;

import com.mannschaft.app.gdpr.entity.AccountPurgeCompletionStatusEntity;
import com.mannschaft.app.gdpr.event.AccountPurgedEvent;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Set;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** 再開監査の強匿名化・再試行・本人取得を実DBで検証する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ModuleEventResumeGdprIT extends AbstractMySqlIntegrationTest {
    private static final long OWNER = 918340001L;
    private static final long OTHER = 918340002L;
    @Autowired private TransactionTemplate tx;
    @Autowired private EntityManager em;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ApplicationEventPublisher publisher;
    @Autowired private GdprPurgeRetryFacade retry;
    @Autowired private PersonalDataPrefetcher prefetcher;
    @Autowired private PersonalDataCollector collector;
    @Autowired private AccountPurgeService purge;
    @Autowired @org.springframework.beans.factory.annotation.Qualifier("purge-pool") private java.util.concurrent.Executor purgePool;
    @Autowired private com.mannschaft.app.auth.service.UserService users;

    private void seed(long user, String reason) {
        jdbc.update("INSERT INTO module_event_resume_audits (id, publication_id, actor_user_id, reason, created_at) VALUES (UUID_TO_BIN(UUID()), UUID_TO_BIN(UUID()), ?, ?, NOW(6))", user, reason);
    }
    private void pending(long user) {
        tx.executeWithoutResult(s -> {
            var entity = new AccountPurgeCompletionStatusEntity();
            entity.setUserId(user); entity.setDomainName("moduleevent"); entity.setStatus("PENDING");
            entity.setEmailHash("a".repeat(64)); entity.setAttemptedAt(LocalDateTime.now()); em.persist(entity);
        });
    }
    private void cleanup() {
        jdbc.update("DELETE FROM module_event_resume_audits WHERE actor_user_id IN (?, ?)", OWNER, OTHER);
        jdbc.update("DELETE FROM module_event_resume_actor_states WHERE actor_user_id IN (?, ?)", OWNER, OTHER);
        jdbc.update("DELETE FROM account_purge_completion_status WHERE user_id IN (?, ?) AND domain_name = 'moduleevent'", OWNER, OTHER);
    }
    @Test void purgeEventRedactsOnlyOwnerAndMarksSuccess() {
        cleanup();
        try {
            seed(OWNER, "本人理由"); seed(OTHER, "他人理由"); pending(OWNER);
            tx.executeWithoutResult(s -> publisher.publishEvent(new AccountPurgedEvent(OWNER, "a".repeat(64))));
            await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
                assertThat(jdbc.queryForObject("SELECT reason FROM module_event_resume_audits WHERE actor_user_id = ?", String.class, OWNER)).isEqualTo("[REDACTED]");
                assertThat(jdbc.queryForObject("SELECT status FROM account_purge_completion_status WHERE user_id = ? AND domain_name = 'moduleevent'", String.class, OWNER)).isEqualTo("SUCCESS");
            });
            assertThat(jdbc.queryForObject("SELECT reason FROM module_event_resume_audits WHERE actor_user_id = ?", String.class, OTHER)).isEqualTo("他人理由");
            assertThat(jdbc.queryForObject("SELECT purged FROM module_event_resume_actor_states WHERE actor_user_id = ?", Boolean.class, OWNER)).isTrue();
        } finally { cleanup(); }
    }
    @Test void retryRedactsAndCompletesPending() {
        cleanup();
        try {
            seed(OWNER, "本人理由"); pending(OWNER);
            var result = retry.retryDomainPurge(OWNER, "moduleevent");
            assertThat(result.succeeded()).isTrue();
            assertThat(result.newStatus()).isEqualTo("SUCCESS");
            assertThat(jdbc.queryForObject("SELECT completed_at FROM account_purge_completion_status WHERE user_id = ? AND domain_name = 'moduleevent'", java.sql.Timestamp.class, OWNER)).isNotNull();
            assertThat(jdbc.queryForObject("SELECT reason FROM module_event_resume_audits WHERE actor_user_id = ?", String.class, OWNER)).isEqualTo("[REDACTED]");
        } finally { cleanup(); }
    }
    @Test void actualPurgeRegistersAndCompletesModuleEvent() {
        @SuppressWarnings("unchecked")
        org.springframework.data.redis.core.ValueOperations<String, String> ops = org.mockito.Mockito.mock(org.springframework.data.redis.core.ValueOperations.class);
        org.mockito.Mockito.when(redisTemplate.opsForValue()).thenReturn(ops);
        Long user = tx.execute(s -> {
            var u = com.mannschaft.app.auth.entity.UserEntity.builder().email("c6-" + System.nanoTime() + "@example.test")
                    .lastName("試験").firstName("本人").displayName("本人")
                    .status(com.mannschaft.app.auth.entity.UserEntity.UserStatus.ACTIVE).locale("ja").timezone("Asia/Tokyo").isSearchable(true).build();
            em.persist(u); em.flush(); return u.getId();
        });
        try {
            seed(user, "消去すべき理由");
            users.requestWithdrawal(user, new com.mannschaft.app.auth.dto.RequestWithdrawalRequest(null));
            jdbc.update("UPDATE users SET deleted_at = DATE_SUB(NOW(), INTERVAL 31 DAY) WHERE id = ?", user);
            purge.purgeExpiredAccounts();
            await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_purge_completion_status WHERE user_id = ? AND domain_name = 'moduleevent' AND status = 'SUCCESS'", Long.class, user)).isEqualTo(1L);
                assertThat(jdbc.queryForObject("SELECT reason FROM module_event_resume_audits WHERE actor_user_id = ?", String.class, user)).isEqualTo("[REDACTED]");
            });
        } finally {
            var pool = (org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor) purgePool;
            await().atMost(Duration.ofSeconds(30)).until(() -> pool.getActiveCount() == 0 && pool.getThreadPoolExecutor().getQueue().isEmpty());
            jdbc.update("DELETE FROM module_event_resume_audits WHERE actor_user_id = ?", user);
            jdbc.update("DELETE FROM module_event_resume_actor_states WHERE actor_user_id = ?", user);
            jdbc.update("DELETE FROM account_purge_completion_status WHERE user_id = ?", user);
            jdbc.update("DELETE FROM users WHERE id = ?", user);
        }
    }
    @Test void failedEventKeepsPendingAndRetryRecovers() throws Exception {
        cleanup();
        try {
            seed(OWNER, "本人理由"); pending(OWNER);
            try (var c = java.sql.DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()); var st = c.createStatement()) {
                st.execute("CREATE TRIGGER c6_event_failure BEFORE UPDATE ON module_event_resume_audits FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'c6 failure'");
            }
            tx.executeWithoutResult(s -> publisher.publishEvent(new AccountPurgedEvent(OWNER, "a".repeat(64))));
            var pool = (org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor) purgePool;
            await().atMost(Duration.ofSeconds(30)).until(() -> pool.getActiveCount() == 0 && pool.getThreadPoolExecutor().getQueue().isEmpty());
            assertThat(jdbc.queryForObject("SELECT status FROM account_purge_completion_status WHERE user_id = ? AND domain_name = 'moduleevent'", String.class, OWNER)).isEqualTo("PENDING");
            assertThat(jdbc.queryForObject("SELECT reason FROM module_event_resume_audits WHERE actor_user_id = ?", String.class, OWNER)).isEqualTo("本人理由");
            try (var c = java.sql.DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()); var st = c.createStatement()) { st.execute("DROP TRIGGER c6_event_failure"); }
            assertThat(retry.retryDomainPurge(OWNER, "moduleevent").succeeded()).isTrue();
        } finally {
            try (var c = java.sql.DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()); var st = c.createStatement()) { st.execute("DROP TRIGGER IF EXISTS c6_event_failure"); }
            cleanup();
        }
    }
    @Test void failedRetryKeepsPendingThenRecovers() throws Exception {
        cleanup();
        try {
            seed(OWNER, "本人理由"); pending(OWNER);
            try (var c = java.sql.DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()); var st = c.createStatement()) {
                st.execute("CREATE TRIGGER c6_retry_failure BEFORE UPDATE ON module_event_resume_audits FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'c6 failure'");
            }
            var failed = retry.retryDomainPurge(OWNER, "moduleevent");
            assertThat(failed.succeeded()).isFalse(); assertThat(failed.newStatus()).isEqualTo("PENDING");
            assertThat(jdbc.queryForObject("SELECT reason FROM module_event_resume_audits WHERE actor_user_id = ?", String.class, OWNER)).isEqualTo("本人理由");
            try (var c = java.sql.DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()); var st = c.createStatement()) { st.execute("DROP TRIGGER c6_retry_failure"); }
            assertThat(retry.retryDomainPurge(OWNER, "moduleevent").succeeded()).isTrue();
        } finally {
            try (var c = java.sql.DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()); var st = c.createStatement()) { st.execute("DROP TRIGGER IF EXISTS c6_retry_failure"); }
            cleanup();
        }
    }
    @Test void concurrentSuccessIsNotOverwrittenByFailedRetry() throws Exception {
        cleanup();
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try (var lock = java.sql.DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             var observer = java.sql.DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword())) {
            seed(OWNER, "本人理由"); pending(OWNER);
            try (var st = lock.createStatement()) {
                st.execute("CREATE TRIGGER c6_race_failure BEFORE UPDATE ON module_event_resume_audits FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'c6 failure'");
            }
            lock.setAutoCommit(false);
            try (var st = lock.createStatement()) {
                st.executeQuery("SELECT id FROM account_purge_completion_status WHERE user_id = " + OWNER + " AND domain_name = 'moduleevent' FOR UPDATE").close();
            }
            var pendingRetry = executor.submit(() -> retry.retryDomainPurge(OWNER, "moduleevent"));
            await().atMost(Duration.ofSeconds(20)).until(() -> {
                try (var st = observer.createStatement(); var rows = st.executeQuery("SELECT COUNT(*) FROM performance_schema.data_lock_waits")) {
                    rows.next(); return rows.getLong(1) > 0;
                }
            });
            try (var st = lock.createStatement()) {
                st.executeUpdate("UPDATE account_purge_completion_status SET status = 'SUCCESS', completed_at = NOW() WHERE user_id = " + OWNER + " AND domain_name = 'moduleevent'");
            }
            lock.commit();
            var result = pendingRetry.get(20, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(result.succeeded()).isFalse();
            assertThat(result.newStatus()).isEqualTo("SUCCESS");
            assertThat(jdbc.queryForObject("SELECT retry_count FROM account_purge_completion_status WHERE user_id = ? AND domain_name = 'moduleevent'", Integer.class, OWNER)).isEqualTo(1);
        } finally {
            executor.shutdownNow();
            try (var c = java.sql.DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()); var st = c.createStatement()) { st.execute("DROP TRIGGER IF EXISTS c6_race_failure"); }
            cleanup();
        }
    }
    @Test void auditCategoryExportsBothOwnerFilesOnly() {
        cleanup();
        try {
            seed(OWNER, "本人理由"); seed(OTHER, "他人理由");
            var files = collector.collect(OWNER, Set.of("audit_logs"), prefetcher.prefetch(OWNER, Set.of("audit_logs")));
            assertThat(files).containsKeys("audit_logs.json", "module_event_resume_audits.json", "module_event_resume_actor_states.json");
            assertThat(files.get("module_event_resume_audits.json")).contains("本人理由").doesNotContain("他人理由");
            assertThat(files.get("module_event_resume_actor_states.json")).isEqualTo("[]");
        } finally { cleanup(); }
    }
}
