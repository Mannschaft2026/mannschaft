package com.mannschaft.app.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import jakarta.persistence.EntityManager;
import java.sql.DriverManager;
import java.util.Map;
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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.DockerClientFactory;

/** 専用 MySQL でアプリの JPA と状態行ロックの実 TX 境界を確認する。 */
@SpringBootTest(properties = {"spring.flyway.enabled=true", "spring.jpa.hibernate.ddl-auto=none"})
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
    }

    @MockitoBean private StringRedisTemplate redisTemplate;
    @Autowired private EntityManager entityManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private UserEmailRotationState rotationState;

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
