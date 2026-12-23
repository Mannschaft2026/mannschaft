package com.mannschaft.app.auth.service;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.mannschaft.app.support.test.BoundSqlCapture;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MySQLContainer;

/** 鍵移行の実 Flyway スキーマを共有する。コンテナは Spring のキャッシュと同じ JVM スコープで維持する。 */
@SpringBootTest(properties = {"spring.flyway.enabled=true", "spring.jpa.hibernate.ddl-auto=none",
        "mannschaft.user-email.lookup-next-key-id=v2",
        "mannschaft.user-email.lookup-next-key=AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI="})
@ActiveProfiles("test")
abstract class UserEmailRotationMySqlTestSupport {
    protected static final String SCHEMA_LOCK = "user-email-rotation-mysql";
    protected static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("email_rotation_tx").withUsername("test").withPassword("test")
            .withCommand("--log-bin-trust-function-creators=1").withTmpFs(Map.of("/var/lib/mysql", "rw"));

    static {
        // AbstractMySqlIntegrationTest と同じく、テストクラス終了時には止めず Ryuk に破棄を任せる。
        if (dockerAvailable()) MYSQL.start();
    }

    static boolean dockerAvailable() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        } catch (Exception unavailable) {
            return false;
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.datasource.hikari.data-source-properties.queryInterceptors", BoundSqlCapture.class::getName);
    }

    @MockitoBean protected StringRedisTemplate redisTemplate;
    @MockitoSpyBean protected UserEmailDualWriteAuthorization dualAuthorization;
    @MockitoSpyBean protected UserEmailRotationQuiescence quiescence;

    @BeforeEach
    void stubRedisTemplateValueOperations() {
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> operations = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(operations);
    }
}
