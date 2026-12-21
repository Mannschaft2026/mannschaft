package com.mannschaft.app.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.mannschaft.app.auth.dto.LoginRequest;
import com.mannschaft.app.auth.dto.LoginResponse;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.support.test.BoundSqlCapture;
import jakarta.persistence.EntityManager;
import java.sql.DriverManager;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.DockerClientFactory;

/** 専用 MySQL でアプリの JPA と状態行ロックの実 TX 境界を確認する。 */
@SpringBootTest(properties = {"spring.flyway.enabled=true", "spring.jpa.hibernate.ddl-auto=none",
        "mannschaft.user-email.lookup-next-key-id=v2",
        "mannschaft.user-email.lookup-next-key=AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI="})
@ActiveProfiles("test")
@EnabledIf("dockerAvailable")
class UserEmailRotationTransactionMySqlIT {
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("email_rotation_tx").withUsername("test").withPassword("test")
            .withCommand("--log-bin-trust-function-creators=1").withTmpFs(Map.of("/var/lib/mysql", "rw"));

    static {
        if (dockerAvailable()) MYSQL.start();
    }

    static boolean dockerAvailable() {
        try { return DockerClientFactory.instance().isDockerAvailable(); }
        catch (Exception e) { return false; }
    }

    @AfterAll
    static void stopContainer() { MYSQL.stop(); }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.datasource.hikari.data-source-properties.queryInterceptors",
                com.mannschaft.app.support.test.BoundSqlCapture.class::getName);
    }

    @MockitoBean private StringRedisTemplate redisTemplate;
    @MockitoSpyBean private UserEmailDualWriteAuthorization dualAuthorization;
    @MockitoSpyBean private UserEmailRotationQuiescence quiescence;
    @Autowired private EntityManager entityManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private UserEmailRotationState rotationState;
    @Autowired private UserEmailKeySet emailKeys;
    @Autowired private com.mannschaft.app.common.EncryptionService encryptionService;
    @Autowired private UserEmailLookup emailLookup;
    @Autowired private AuthService authService;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private UserEmailRotationPageVerifier pageVerifier;
    @Autowired private UserEmailRotationPageBackfill pageBackfill;
    @Autowired private UserEmailRotationFullVerifier fullVerifier;
    @Autowired private com.mannschaft.app.auth.repository.UserRepository users;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void stubRedis() {
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(ops);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_email_key_metadata WHERE singleton_key = 1",
                Long.class)).isEqualTo(1L);
    }

    @Test
    void stateLockAndJpaShareTransactionUntilCommit() throws Exception {
        var started = new CountDownLatch(1);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var tx = new TransactionTemplate(transactionManager);
            @SuppressWarnings("unchecked")
            var future = new java.util.concurrent.Future<?>[1];
            tx.executeWithoutResult(status -> {
                rotationState.lockForSingleWriter();
                Number jpaId = (Number) entityManager.createNativeQuery("SELECT CONNECTION_ID()").getSingleResult();
                assertThat(jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class)).isEqualTo(jpaId.longValue());
                future[0] = pool.submit(() -> tx.executeWithoutResult(other -> {
                    started.countDown();
                    jdbc.update("UPDATE user_email_key_metadata SET migration_epoch = migration_epoch + 1 "
                            + "WHERE singleton_key = 1");
                }));
                try {
                    assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
                    awaitLockWait(future[0]);
                    assertThat(future[0].isDone()).isFalse();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            future[0].get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void userInsertWaitsForEpochTransitionLock() throws Exception {
        var started = new CountDownLatch(1);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var tx = new TransactionTemplate(transactionManager);
            @SuppressWarnings("unchecked")
            var future = new java.util.concurrent.Future<?>[1];
            tx.executeWithoutResult(status -> {
                jdbc.queryForObject("SELECT migration_epoch FROM user_email_key_metadata "
                        + "WHERE singleton_key = 1 FOR UPDATE", Long.class);
                future[0] = pool.submit(() -> tx.executeWithoutResult(other -> {
                    started.countDown();
                    var user = com.mannschaft.app.auth.entity.UserEntity.builder()
                            .email("epoch-" + java.util.UUID.randomUUID() + "@example.test")
                            .lastName("照合").firstName("試験").displayName("照合試験")
                            .status(com.mannschaft.app.auth.entity.UserEntity.UserStatus.ACTIVE)
                            .isSearchable(true).locale("ja").timezone("Asia/Tokyo").build();
                    entityManager.persist(user);
                    entityManager.flush();
                }));
                try {
                    assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
                    awaitLockWait(future[0]);
                    assertThat(future[0].isDone()).isFalse();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            future[0].get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void singleSlotBUsesOnlyCurrentKeyForInsertChangeAndLookup() {
        jdbc.execute("ALTER TABLE users MODIFY email_lookup VARCHAR(64) NULL");
        try {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                status.setRollbackOnly();
                jdbc.update("UPDATE user_email_key_metadata SET active_slot = 'B' WHERE singleton_key = 1");
                var user = insertRotationUser("single-b-cafe@example.test");
                assertThat(user.getEmailLookup()).isNull();
                assertThat(user.getEmailLookupNext()).isEqualTo(emailLookup.key("single-b-cafe@example.test"));
                entityManager.clear();

                var fetched = users.findByEmail("SINGLE-B-CAFÉ@example.test").orElseThrow();
                fetched.updateEmail("single-b-changed@example.test");
                entityManager.flush();
                entityManager.clear();

                assertThat(users.findByEmail("single-b-cafe@example.test")).isEmpty();
                var changed = users.findByEmail("single-b-changed@example.test").orElseThrow();
                assertThat(changed.getEmailLookup()).isNull();
                assertThat(changed.getEmailLookupNext()).isEqualTo(emailLookup.key("single-b-changed@example.test"));
                changed.requestDeletion();
                entityManager.flush();
                entityManager.clear();
                assertThat(users.findByEmail("single-b-changed@example.test")).isEmpty();
                assertThat(users.findByEmailIncludingDeleted("single-b-changed@example.test")).isPresent();
            });
        } finally {
            jdbc.execute("ALTER TABLE users MODIFY email_lookup VARCHAR(64) NOT NULL");
        }
    }

    @Test
    void promotedSlotBKeepsBothSlotsForInsertChangeAndLookup() {
        org.mockito.Mockito.doReturn(true).when(dualAuthorization).allowed();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            status.setRollbackOnly();
            jdbc.update("UPDATE user_email_key_metadata SET active_slot = 'B', migration_state = 'PROMOTED', "
                            + "pending_key_id = ?, pending_key_check = ? WHERE singleton_key = 1",
                    emailKeys.nextId(), emailKeys.next("users.email.lookup-key-check:v1"));
            var user = insertRotationUser("promoted-b-cafe@example.test");
            var inserted = emailLookup.dualValues(user.getEmail(), UserEmailLookup.Slot.B);
            assertThat(user.getEmailLookup()).isEqualTo(inserted.a());
            assertThat(user.getEmailLookupNext()).isEqualTo(inserted.b());
            entityManager.clear();

            var fetched = users.findByEmail("PROMOTED-B-CAFÉ@example.test").orElseThrow();
            fetched.updateEmail("promoted-b-changed@example.test");
            entityManager.flush();
            entityManager.clear();
            var changed = users.findByEmail("promoted-b-changed@example.test").orElseThrow();
            var expected = emailLookup.dualValues(changed.getEmail(), UserEmailLookup.Slot.B);
            assertThat(changed.getEmailLookup()).isEqualTo(expected.a());
            assertThat(changed.getEmailLookupNext()).isEqualTo(expected.b());
            assertThat(users.findByEmail("promoted-b-cafe@example.test")).isEmpty();
        });
    }

    private com.mannschaft.app.auth.entity.UserEntity insertRotationUser(String email) {
        var user = com.mannschaft.app.auth.entity.UserEntity.builder().email(email)
                .lastName("照合").firstName("試験").displayName("照合試験")
                .status(com.mannschaft.app.auth.entity.UserEntity.UserStatus.ACTIVE)
                .isSearchable(true).locale("ja").timezone("Asia/Tokyo").build();
        entityManager.persist(user);
        entityManager.flush();
        return user;
    }

    @Test
    void dualStateIsRejectedWithoutAuthorization() {
        setDualState();
        try {
            assertThatThrownBy(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                var user = com.mannschaft.app.auth.entity.UserEntity.builder()
                        .email("dual-denied-" + java.util.UUID.randomUUID() + "@example.test")
                        .lastName("照合").firstName("試験").displayName("照合試験")
                        .status(com.mannschaft.app.auth.entity.UserEntity.UserStatus.ACTIVE)
                        .isSearchable(true).locale("ja").timezone("Asia/Tokyo").build();
                entityManager.persist(user);
                entityManager.flush();
            })).isInstanceOf(IllegalStateException.class).hasMessageContaining("許可されていません");
        } finally {
            clearDualState();
        }
    }

    @Test
    void dualStateWritesBothSlotsForNewUser() {
        org.mockito.Mockito.doReturn(true).when(dualAuthorization).allowed();
        String email = "dual-new-" + java.util.UUID.randomUUID() + "@example.test";
        var expected = emailLookup.dualValues(email, UserEmailLookup.Slot.A);
        setDualState();
        try {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                var user = com.mannschaft.app.auth.entity.UserEntity.builder()
                        .email(email).lastName("照合").firstName("試験").displayName("照合試験")
                        .status(com.mannschaft.app.auth.entity.UserEntity.UserStatus.ACTIVE)
                        .isSearchable(true).locale("ja").timezone("Asia/Tokyo").build();
                entityManager.persist(user);
                entityManager.flush();
                var stored = jdbc.queryForMap("SELECT email_lookup, email_lookup_next FROM users WHERE id = ?", user.getId());
                assertThat(stored.get("email_lookup")).isEqualTo(expected.a());
                assertThat(stored.get("email_lookup_next")).isEqualTo(expected.b());
            });
        } finally {
            clearDualState();
        }
    }

    @Test
    void dualStateUpdatesBothSlotsForExistingUser() {
        org.mockito.Mockito.doReturn(true).when(dualAuthorization).allowed();
        var tx = new TransactionTemplate(transactionManager);
        Long id = tx.execute(status -> {
            var user = com.mannschaft.app.auth.entity.UserEntity.builder()
                    .email("dual-old-" + java.util.UUID.randomUUID() + "@example.test")
                    .lastName("照合").firstName("試験").displayName("照合試験")
                    .status(com.mannschaft.app.auth.entity.UserEntity.UserStatus.ACTIVE)
                    .isSearchable(true).locale("ja").timezone("Asia/Tokyo").build();
            entityManager.persist(user);
            return user.getId();
        });
        String newEmail = "dual-update-" + java.util.UUID.randomUUID() + "@example.test";
        var expected = emailLookup.dualValues(newEmail, UserEmailLookup.Slot.A);
        setDualState();
        try {
            tx.executeWithoutResult(status -> {
                var user = entityManager.find(com.mannschaft.app.auth.entity.UserEntity.class, id);
                user.updateEmail(newEmail);
                entityManager.flush();
                var stored = jdbc.queryForMap("SELECT email_lookup, email_lookup_next FROM users WHERE id = ?", id);
                assertThat(stored.get("email_lookup")).isEqualTo(expected.a());
                assertThat(stored.get("email_lookup_next")).isEqualTo(expected.b());
            });
        } finally {
            clearDualState();
        }
    }

    @Test
    void dualLookupFindsPartialAndCompleteRowsAndRejectsDifferentIds() {
        String partialEmail = "dual-partial-" + java.util.UUID.randomUUID() + "@example.test";
        String completeEmail = "dual-complete-" + java.util.UUID.randomUUID() + "@example.test";
        var tx = new TransactionTemplate(transactionManager);
        Long partialId = tx.execute(status -> {
            var user = com.mannschaft.app.auth.entity.UserEntity.builder().email(partialEmail)
                    .lastName("照合").firstName("試験").displayName("照合試験")
                    .status(com.mannschaft.app.auth.entity.UserEntity.UserStatus.ACTIVE)
                    .isSearchable(true).locale("ja").timezone("Asia/Tokyo").build();
            entityManager.persist(user);
            return user.getId();
        });
        org.mockito.Mockito.doReturn(true).when(dualAuthorization).allowed();
        setDualState();
        Long completeId = null;
        try {
            completeId = tx.execute(status -> {
                var user = com.mannschaft.app.auth.entity.UserEntity.builder().email(completeEmail)
                        .lastName("照合").firstName("試験").displayName("照合試験")
                        .status(com.mannschaft.app.auth.entity.UserEntity.UserStatus.ACTIVE)
                        .isSearchable(true).locale("ja").timezone("Asia/Tokyo").build();
                entityManager.persist(user);
                return user.getId();
            });
            assertThat(users.findByEmail(partialEmail)).isPresent().get()
                    .extracting(com.mannschaft.app.auth.entity.UserEntity::getId).isEqualTo(partialId);
            assertThat(users.findByEmail(completeEmail)).isPresent().get()
                    .extracting(com.mannschaft.app.auth.entity.UserEntity::getId).isEqualTo(completeId);
            var partialKeys = emailLookup.dualValues(partialEmail, UserEmailLookup.Slot.A);
            jdbc.update("UPDATE users SET email_lookup_next = ? WHERE id = ?", partialKeys.b(), completeId);
            assertThatThrownBy(() -> users.findByEmail(partialEmail))
                    .hasRootCauseInstanceOf(IllegalStateException.class).hasMessageContaining("異なる利用者");
            assertThatThrownBy(() -> authService.login(
                    new com.mannschaft.app.auth.dto.LoginRequest(partialEmail, "Passw0rd!", false, null),
                    "127.0.0.1", "synthetic-test"))
                    .hasRootCauseInstanceOf(IllegalStateException.class).hasMessageContaining("異なる利用者");
        } finally {
            if (completeId != null) jdbc.update("DELETE FROM users WHERE id = ?", completeId);
            if (partialId != null) jdbc.update("DELETE FROM users WHERE id = ?", partialId);
            clearDualState();
        }
    }

    @Test
    void missingMetadataIsNotAnEmptyLookup() {
        jdbc.update("DELETE FROM user_email_key_metadata WHERE singleton_key = 1");
        try {
            assertThatThrownBy(() -> users.findByEmail("no-such-user@example.test"))
                    .hasRootCauseInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("メール照合状態を取得できません");
            assertThatThrownBy(() -> authService.login(
                    new com.mannschaft.app.auth.dto.LoginRequest("no-such-user@example.test", "Passw0rd!", false, null),
                    "127.0.0.1", "synthetic-test"))
                    .hasRootCauseInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("メール照合状態を取得できません");
        } finally {
            jdbc.update("INSERT INTO user_email_key_metadata (singleton_key, lookup_key_check, active_slot, "
                            + "active_key_id, migration_state, migration_epoch) VALUES (1, ?, 'A', ?, 'SINGLE', 0)",
                    emailKeys.current("users.email.lookup-key-check:v1"), emailKeys.currentId());
        }
    }

    @Test
    void loginKeepsMatchingWhilePendingLookupIsBackfilled() throws Exception {
        String email = "duallogin-" + UUID.randomUUID() + "@example.test";
        String password = "Passw0rd!";
        var fixture = users.saveAndFlush(UserEntity.builder().email(email)
                .passwordHash(passwordEncoder.encode(password)).lastName("照合").firstName("試験")
                .displayName("照合試験").status(UserEntity.UserStatus.ACTIVE).isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").build());
        Long userId = fixture.getId();
        UUID operation = UUID.randomUUID();
        var admin = new DriverManagerDataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
        var adminSql = new JdbcTemplate(admin);
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var pool = Executors.newSingleThreadExecutor();
        try {
            adminSql.execute("CREATE USER 'rotation_snapshot_fixture'@'%' "
                    + "IDENTIFIED BY 'synthetic-snapshot-password' ACCOUNT LOCK");
            adminSql.execute("ALTER USER IF EXISTS 'root'@'localhost' ACCOUNT LOCK");
            setDualState();
            insertBackfillOperation(operation, userId - 1, userId);
            jdbc.update("UPDATE user_email_rotation_operations "
                            + "SET legacy_writer_user = 'rotation_snapshot_fixture', legacy_writer_host = '%', "
                            + "current_writer_user = SUBSTRING_INDEX(CURRENT_USER(), '@', 1), "
                            + "current_writer_host = SUBSTRING_INDEX(CURRENT_USER(), '@', -1) WHERE id = UUID_TO_BIN(?)", operation.toString());
            long epoch = jdbc.queryForObject("SELECT migration_epoch FROM user_email_key_metadata "
                    + "WHERE singleton_key = 1", Long.class);
            assertThat(jdbc.queryForObject("SELECT email_lookup_next IS NULL FROM users WHERE id = ?",
                    Boolean.class, userId)).isTrue();
            String originalCiphertext = jdbc.queryForObject("SELECT email_ciphertext FROM users WHERE id = ?",
                    String.class, userId);
            var slots = emailLookup.dualValues(email, UserEmailLookup.Slot.A);

            var login = pool.submit(() -> {
                try (var ignored = BoundSqlCapture.pauseAfterEmailSnapshot(reached, release)) {
                    return authService.login(new LoginRequest(email, password, false, null),
                            "127.0.0.1", "synthetic-test").getData();
                }
            });
            assertThat(reached.await(30, TimeUnit.SECONDS)).isTrue();

            // 初回 SELECT の直後に管理補完を別接続で確定し、同じアドレスの予備列だけを埋める。
            var maintenance = new UserEmailRotationMaintenance(admin, emailKeys, encryptionService);
            var page = maintenance.backfill(operation, epoch, 1);
            assertThat(page.count()).isEqualTo(1);
            assertThat(page.lastId()).isEqualTo(userId);
            assertThat(jdbc.queryForObject("SELECT email_lookup = ? AND email_lookup_next = ? "
                            + "AND BINARY email_ciphertext = BINARY ? FROM users WHERE id = ?",
                    Boolean.class, slots.a(), slots.b(), originalCiphertext, userId)).isTrue();

            release.countDown();
            assertThat(login.get(30, TimeUnit.SECONDS)).isInstanceOfSatisfying(LoginResponse.class, response -> {
                assertThat(response.getUserId()).isEqualTo(userId);
                assertThat(response.getEmail()).isEqualTo(email);
            });
        } finally {
            release.countDown();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
            jdbc.update("DELETE FROM user_email_rotation_operations WHERE id = UUID_TO_BIN(?)", operation.toString());
            clearDualState();
            jdbc.update("DELETE FROM refresh_tokens WHERE user_id = ?", userId);
            jdbc.update("DELETE FROM users WHERE id = ?", userId);
            adminSql.execute("DROP USER IF EXISTS 'rotation_snapshot_fixture'@'%'");
        }
    }

    @Test
    void pageVerificationUsesBoundedCursorAndRejectsWrongPendingValue() {
        org.mockito.Mockito.doReturn(true).when(dualAuthorization).allowed();
        setDualState();
        var tx = new TransactionTemplate(transactionManager);
        try {
            Long first = tx.execute(status -> insertDualUser("page-a-"));
            Long second = tx.execute(status -> insertDualUser("page-b-"));
            var one = tx.execute(status -> pageVerifier.verifyPage(first - 1, 1));
            assertThat(one.count()).isEqualTo(1);
            assertThat(one.lastId()).isEqualTo(first);
            assertThat(one.hasMore()).isTrue();
            var two = tx.execute(status -> pageVerifier.verifyPage(first, 1));
            assertThat(two.count()).isEqualTo(1);
            assertThat(two.lastId()).isEqualTo(second);
            assertThat(two.hasMore()).isFalse();
            jdbc.update("UPDATE users SET email_lookup_next = ? WHERE id = ?", "0".repeat(64), second);
            assertThatThrownBy(() -> tx.execute(status -> pageVerifier.verifyPage(first, 1)))
                    .isInstanceOf(IllegalStateException.class);
        } finally {
            clearDualState();
        }
    }

    @Test
    void pageVerificationHandlesEmptyFirstAndLaterPages() {
        org.mockito.Mockito.doReturn(true).when(dualAuthorization).allowed();
        setDualState();
        var tx = new TransactionTemplate(transactionManager);
        try {
            tx.executeWithoutResult(status -> {
                jdbc.execute("CREATE TEMPORARY TABLE users (id BIGINT PRIMARY KEY, email_ciphertext TEXT, "
                        + "email_lookup VARCHAR(64), email_lookup_next VARCHAR(64))");
                try {
                    var first = pageVerifier.verifyPage(null, 10);
                    assertThat(first.count()).isZero();
                    assertThat(first.lastId()).isNull();
                    assertThat(first.hasMore()).isFalse();
                    var later = pageVerifier.verifyPage(5L, 10);
                    assertThat(later.count()).isZero();
                    assertThat(later.lastId()).isEqualTo(5L);
                    assertThat(later.hasMore()).isFalse();
                } finally {
                    jdbc.execute("DROP TEMPORARY TABLE users");
                }
            });
        } finally {
            clearDualState();
        }
    }

    @Test
    void backfillPageFillsMissingValueAndCommitsCursor() {
        UUID operation = UUID.randomUUID();
        org.mockito.Mockito.doReturn(true).when(dualAuthorization).allowed();
        setDualState();
        var tx = new TransactionTemplate(transactionManager);
        try {
            Long first = tx.execute(status -> insertDualUser("fill-a-"));
            Long second = tx.execute(status -> insertDualUser("fill-b-"));
            jdbc.update("UPDATE users SET email_lookup_next = NULL WHERE id = ?", first);
            insertBackfillOperation(operation, first - 1, second);
            var summary = tx.execute(status -> pageBackfill.backfillPage(operation, 2));
            assertThat(summary.count()).isEqualTo(2);
            assertThat(summary.lastId()).isEqualTo(second);
            assertThat(summary.hasMore()).isFalse();
            assertThat(jdbc.queryForObject("SELECT email_lookup_next IS NOT NULL FROM users WHERE id = ?",
                    Boolean.class, first)).isTrue();
            assertThat(jdbc.queryForObject("SELECT last_committed_id FROM user_email_rotation_operations "
                    + "WHERE id = UUID_TO_BIN(?)", Long.class, operation.toString())).isEqualTo(second);
            var verified = tx.execute(status -> pageVerifier.verifyPage(first - 1, 2));
            assertThat(verified.count()).isEqualTo(2);
        } finally {
            jdbc.update("DELETE FROM user_email_rotation_operations WHERE id = UUID_TO_BIN(?)", operation.toString());
            clearDualState();
        }
    }

    @Test
    void backfillPageMismatchRollsBackPriorRowAndCursor() {
        UUID operation = UUID.randomUUID();
        org.mockito.Mockito.doReturn(true).when(dualAuthorization).allowed();
        setDualState();
        var tx = new TransactionTemplate(transactionManager);
        try {
            Long first = tx.execute(status -> insertDualUser("rollback-a-"));
            Long second = tx.execute(status -> insertDualUser("rollback-b-"));
            jdbc.update("UPDATE users SET email_lookup_next = NULL WHERE id = ?", first);
            jdbc.update("UPDATE users SET email_lookup_next = ? WHERE id = ?", "f".repeat(64), second);
            insertBackfillOperation(operation, first - 1, second);
            java.util.List<String> statements;
            try (var capture = com.mannschaft.app.support.test.BoundSqlCapture.open()) {
                assertThatThrownBy(() -> tx.execute(status -> pageBackfill.backfillPage(operation, 2)))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("メール照合値が一致しません");
                statements = capture.statements();
            }
            assertThat(statements.stream().anyMatch(sql -> sql.toUpperCase(java.util.Locale.ROOT)
                    .startsWith("UPDATE USERS SET EMAIL_LOOKUP_NEXT"))).isTrue();
            assertThat(statements.stream().noneMatch(sql -> sql.toUpperCase(java.util.Locale.ROOT)
                    .startsWith("UPDATE USER_EMAIL_ROTATION_OPERATIONS"))).isTrue();
            assertThat(jdbc.queryForObject("SELECT email_lookup_next IS NULL FROM users WHERE id = ?",
                    Boolean.class, first)).isTrue();
            assertThat(jdbc.queryForObject("SELECT email_lookup_next FROM users WHERE id = ?",
                    String.class, second)).isEqualTo("f".repeat(64));
            assertThat(jdbc.queryForObject("SELECT last_committed_id FROM user_email_rotation_operations "
                    + "WHERE id = UUID_TO_BIN(?)", Long.class, operation.toString())).isEqualTo(first - 1);
        } finally {
            jdbc.update("DELETE FROM user_email_rotation_operations WHERE id = UUID_TO_BIN(?)", operation.toString());
            clearDualState();
        }
    }

    @Test
    void backfillFirstPageIncludesZeroId() {
        UUID operation = UUID.randomUUID();
        org.mockito.Mockito.doReturn(true).when(dualAuthorization).allowed();
        setDualState();
        String email = "backfill-zero@example.test";
        var slots = emailLookup.dualValues(email, UserEmailLookup.Slot.A);
        var tx = new TransactionTemplate(transactionManager);
        try {
            insertBackfillOperation(operation, null, 0L);
            tx.executeWithoutResult(status -> {
                jdbc.execute("CREATE TEMPORARY TABLE users (id BIGINT PRIMARY KEY, email_ciphertext TEXT, "
                        + "email_lookup VARCHAR(64), email_lookup_next VARCHAR(64))");
                try {
                    jdbc.update("INSERT INTO users (id, email_ciphertext, email_lookup, email_lookup_next) "
                            + "VALUES (0, ?, ?, NULL)", encryptionService.encrypt(email), slots.a());
                    var page = pageBackfill.backfillPage(operation, 1);
                    assertThat(page.count()).isEqualTo(1);
                    assertThat(page.lastId()).isZero();
                    assertThat(page.hasMore()).isFalse();
                    assertThat(jdbc.queryForObject("SELECT email_lookup_next = ? FROM users WHERE id = 0",
                            Boolean.class, slots.b())).isTrue();
                } finally {
                    jdbc.execute("DROP TEMPORARY TABLE users");
                }
            });
            assertThat(jdbc.queryForObject("SELECT last_committed_id FROM user_email_rotation_operations "
                    + "WHERE id = UUID_TO_BIN(?)", Long.class, operation.toString())).isZero();
        } finally {
            jdbc.update("DELETE FROM user_email_rotation_operations WHERE id = UUID_TO_BIN(?)", operation.toString());
            clearDualState();
        }
    }

    @Test
    void backfillFromBToAFillsMissingTargetAndRejectsDifferentDirection() {
        UUID operation = UUID.randomUUID();
        org.mockito.Mockito.doReturn(true).when(dualAuthorization).allowed();
        var tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            setDualState();
            jdbc.update("UPDATE user_email_key_metadata SET active_slot = 'B' WHERE singleton_key = 1");
            insertBackfillOperation(operation, null, 0L);
            jdbc.execute("CREATE TEMPORARY TABLE users (id BIGINT PRIMARY KEY, email_ciphertext TEXT, "
                    + "email_lookup VARCHAR(64), email_lookup_next VARCHAR(64))");
            try {
                String email = "reverse-backfill@example.test";
                var expected = emailLookup.dualValues(email, UserEmailLookup.Slot.B);
                jdbc.update("INSERT INTO users (id, email_ciphertext, email_lookup, email_lookup_next) "
                        + "VALUES (0, ?, NULL, ?)", encryptionService.encrypt(email), expected.b());
                assertThatThrownBy(() -> pageBackfill.backfillPage(operation, 1))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("進捗");
                jdbc.update("UPDATE user_email_rotation_operations SET source_slot = 'B', target_slot = 'A' "
                        + "WHERE id = UUID_TO_BIN(?)", operation.toString());

                var page = pageBackfill.backfillPage(operation, 1);
                assertThat(page.count()).isEqualTo(1);
                assertThat(page.lastId()).isZero();
                assertThat(page.hasMore()).isFalse();
                assertThat(jdbc.queryForObject("SELECT email_lookup = ? AND email_lookup_next = ? FROM users WHERE id = 0",
                        Boolean.class, expected.a(), expected.b())).isTrue();
                assertThat(pageVerifier.verifyPage(null, 1).count()).isEqualTo(1);
                assertThat(jdbc.queryForObject("SELECT last_committed_id FROM user_email_rotation_operations "
                        + "WHERE id = UUID_TO_BIN(?)", Long.class, operation.toString())).isZero();
            } finally {
                jdbc.execute("DROP TEMPORARY TABLE users");
            }
        });
    }

    @Test
    void managedBackfillWaitsForJpaEmailChangeAndKeepsConcurrentInsert() throws Exception {
        var operation = UUID.randomUUID();
        var tx = new TransactionTemplate(transactionManager);
        Long id = tx.execute(status -> insertRotationUser("managed-backfill-before@example.test").getId());
        Long[] inserted = new Long[1];
        var admin = new DriverManagerDataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
        var adminSql = new JdbcTemplate(admin);
        var worker = Executors.newSingleThreadExecutor();
        adminSql.execute("CREATE USER 'rotation_legacy_fixture'@'%' IDENTIFIED BY 'synthetic-legacy-fixture' ACCOUNT LOCK");
        try {
            adminSql.execute("ALTER USER IF EXISTS 'root'@'localhost' ACCOUNT LOCK");
            setDualState();
            insertBackfillOperation(operation, id - 1, id);
            jdbc.update("UPDATE user_email_rotation_operations "
                            + "SET legacy_writer_user = 'rotation_legacy_fixture', legacy_writer_host = '%', "
                            + "current_writer_user = SUBSTRING_INDEX(CURRENT_USER(), '@', 1), "
                            + "current_writer_host = SUBSTRING_INDEX(CURRENT_USER(), '@', -1) WHERE id = UUID_TO_BIN(?)", operation.toString());
            long epoch = jdbc.queryForObject("SELECT migration_epoch FROM user_email_key_metadata WHERE singleton_key = 1",
                    Long.class);
            var maintenance = new UserEmailRotationMaintenance(admin, emailKeys, encryptionService);
            @SuppressWarnings("unchecked")
            java.util.concurrent.Future<UserEmailRotationMaintenance.Page>[] pending = new java.util.concurrent.Future[1];
            tx.executeWithoutResult(status -> {
                rotationState.lockForWriter();
                var original = entityManager.find(com.mannschaft.app.auth.entity.UserEntity.class,
                        id, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
                original.updateEmail("managed-backfill-after@example.test");
                inserted[0] = insertRotationUser("managed-backfill-inserted@example.test").getId();
                pending[0] = worker.submit(() -> maintenance.backfill(operation, epoch, 1));
                try {
                    awaitLockWait(pending[0]);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });

            assertThat(pending[0].get(15, TimeUnit.SECONDS).lastId()).isEqualTo(id);
            assertThat(users.findByEmail("managed-backfill-before@example.test")).isEmpty();
            for (String email : java.util.List.of("managed-backfill-after@example.test",
                    "managed-backfill-inserted@example.test")) {
                var user = users.findByEmail(email).orElseThrow();
                var keys = emailLookup.dualValues(email, UserEmailLookup.Slot.A);
                assertThat(user.getEmailLookup()).isEqualTo(keys.a());
                assertThat(user.getEmailLookupNext()).isEqualTo(keys.b());
            }
        } finally {
            worker.shutdownNow();
            assertThat(worker.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
            jdbc.update("DELETE FROM user_email_rotation_operations WHERE id = UUID_TO_BIN(?)", operation.toString());
            clearDualState();
            jdbc.update("DELETE FROM users WHERE id = ?", id);
            if (inserted[0] != null) jdbc.update("DELETE FROM users WHERE id = ?", inserted[0]);
            adminSql.execute("DROP USER 'rotation_legacy_fixture'@'%'");
        }
    }

    @Test
    void fullVerificationPersistsEpochAndTotalOnlyAfterAllPages() {
        UUID operation = UUID.randomUUID();
        org.mockito.Mockito.doReturn(true).when(dualAuthorization).allowed();
        org.mockito.Mockito.doNothing().when(quiescence).requireStopped();
        setDualState();
        try {
            insertBackfillOperation(operation, 3L, 3L);
            jdbc.update("UPDATE user_email_rotation_operations SET phase = 'VERIFY' WHERE id = UUID_TO_BIN(?)",
                    operation.toString());
            long epoch = jdbc.queryForObject("SELECT migration_epoch FROM user_email_key_metadata WHERE singleton_key = 1", Long.class);
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> withVerificationUsers(false,
                    () -> fullVerifier.verify(operation, 1, 3)));
            assertThat(jdbc.queryForObject("SELECT verified_epoch FROM user_email_rotation_operations WHERE id = UUID_TO_BIN(?)",
                    Long.class, operation.toString())).isEqualTo(epoch);
            assertThat(jdbc.queryForObject("SELECT verified_count FROM user_email_rotation_operations WHERE id = UUID_TO_BIN(?)",
                    Long.class, operation.toString())).isEqualTo(3L);
            assertThat(jdbc.queryForObject("SELECT phase FROM user_email_rotation_operations WHERE id = UUID_TO_BIN(?)",
                    String.class, operation.toString())).isEqualTo("VERIFIED");
        } finally {
            jdbc.update("DELETE FROM user_email_rotation_operations WHERE id = UUID_TO_BIN(?)", operation.toString());
            clearDualState();
        }
    }

    @Test
    void fullVerificationRejectsMissingLastPageAndLeavesEvidenceUnchanged() {
        assertFullVerificationRejected(true, false, 3, "欠落");
    }

    @Test
    void fullVerificationRejectsDifferentEpochAndLeavesEvidenceUnchanged() {
        assertFullVerificationRejected(false, true, 3, "進捗");
    }

    @Test
    void fullVerificationRejectsCountMismatchAndLeavesEvidenceUnchanged() {
        assertFullVerificationRejected(false, false, 4, "件数");
    }

    @Test
    void fullVerificationRejectsUnprovenQuiescence() {
        assertThatThrownBy(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                fullVerifier.verify(UUID.randomUUID(), 1, 0)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("停止を証明できません");
    }

    private void assertFullVerificationRejected(boolean missingLast, boolean wrongEpoch, long expected, String reason) {
        UUID operation = UUID.randomUUID();
        org.mockito.Mockito.doReturn(true).when(dualAuthorization).allowed();
        org.mockito.Mockito.doNothing().when(quiescence).requireStopped();
        setDualState();
        try {
            insertBackfillOperation(operation, 3L, 3L);
            jdbc.update("UPDATE user_email_rotation_operations SET phase = 'VERIFY', source_epoch = source_epoch + ? "
                    + "WHERE id = UUID_TO_BIN(?)", wrongEpoch ? 1 : 0, operation.toString());
            try (var capture = com.mannschaft.app.support.test.BoundSqlCapture.open()) {
                assertThatThrownBy(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                        withVerificationUsers(missingLast, () -> fullVerifier.verify(operation, 1, expected))))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining(reason);
                if (missingLast) {
                    assertThat(capture.statements().stream().filter(sql -> sql.toUpperCase(java.util.Locale.ROOT)
                            .contains("FROM USERS") && sql.toUpperCase(java.util.Locale.ROOT)
                            .contains("FOR SHARE")).count()).isGreaterThanOrEqualTo(3);
                }
            }
            assertThat(jdbc.queryForObject("SELECT verified_epoch IS NULL AND verified_count IS NULL "
                    + "AND phase = 'VERIFY' FROM user_email_rotation_operations WHERE id = UUID_TO_BIN(?)",
                    Boolean.class, operation.toString())).isTrue();
        } finally {
            jdbc.update("DELETE FROM user_email_rotation_operations WHERE id = UUID_TO_BIN(?)", operation.toString());
            clearDualState();
        }
    }

    private void withVerificationUsers(boolean missingLast, Runnable action) {
        jdbc.execute("CREATE TEMPORARY TABLE users (id BIGINT PRIMARY KEY, email_ciphertext TEXT, "
                + "email_lookup VARCHAR(64), email_lookup_next VARCHAR(64))");
        try {
            for (long id = 1; id <= 3; id++) {
                String email = "verification-" + id + "@example.test";
                var slots = emailLookup.dualValues(email, UserEmailLookup.Slot.A);
                jdbc.update("INSERT INTO users (id, email_ciphertext, email_lookup, email_lookup_next) VALUES (?, ?, ?, ?)",
                        id, encryptionService.encrypt(email), slots.a(), missingLast && id == 3 ? null : slots.b());
            }
            action.run();
        } finally {
            jdbc.execute("DROP TEMPORARY TABLE users");
        }
    }

    private void insertBackfillOperation(UUID id, Long cursor, Long highWater) {
        Long epoch = jdbc.queryForObject("SELECT migration_epoch FROM user_email_key_metadata WHERE singleton_key = 1",
                Long.class);
        jdbc.update("INSERT INTO user_email_rotation_operations (id, active_key, source_epoch, source_slot, "
                        + "target_slot, phase, high_water_id, last_committed_id, created_at, updated_at) "
                        + "VALUES (UUID_TO_BIN(?), 1, ?, 'A', 'B', 'BACKFILL', ?, ?, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))",
                id.toString(), epoch, highWater, cursor);
    }

    private Long insertDualUser(String prefix) {
        var user = com.mannschaft.app.auth.entity.UserEntity.builder()
                .email(prefix + java.util.UUID.randomUUID() + "@example.test")
                .lastName("照合").firstName("試験").displayName("照合試験")
                .status(com.mannschaft.app.auth.entity.UserEntity.UserStatus.ACTIVE)
                .isSearchable(true).locale("ja").timezone("Asia/Tokyo").build();
        entityManager.persist(user);
        entityManager.flush();
        return user.getId();
    }

    private void setDualState() {
        jdbc.update("UPDATE user_email_key_metadata SET migration_state = 'DUAL', pending_key_id = ?, "
                        + "pending_key_check = ? WHERE singleton_key = 1",
                emailKeys.nextId(), emailKeys.next("users.email.lookup-key-check:v1"));
    }

    private void clearDualState() {
        jdbc.update("UPDATE user_email_key_metadata SET migration_state = 'SINGLE', pending_key_id = NULL, "
                + "pending_key_check = NULL WHERE singleton_key = 1");
    }

    private void awaitLockWait(java.util.concurrent.Future<?> worker) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        try (var observer = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             var s = observer.createStatement()) {
            while (System.nanoTime() < deadline) {
                if (worker.isDone()) {
                    worker.get(); // worker の異常終了を期待するロック待ちと混同しない。
                    throw new IllegalStateException("writer が状態行のロック待ちをせず完了しました");
                }
                try (var rows = s.executeQuery("SELECT COUNT(*) FROM performance_schema.data_lock_waits")) {
                    if (rows.next() && rows.getLong(1) > 0) return;
                }
                Thread.sleep(50);
            }
        }
        throw new IllegalStateException("状態行のロック待ちを観測できませんでした");
    }

    @Test
    void unrelatedTransactionManagerMustNotAuthorizeStateLock() {
        var otherDataSource = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        var otherTx = new TransactionTemplate(new DataSourceTransactionManager(otherDataSource));
        assertThatThrownBy(() -> otherTx.executeWithoutResult(status -> rotationState.lockForSingleWriter()))
                .isInstanceOf(IllegalStateException.class);
    }
}
