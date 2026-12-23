package com.mannschaft.app.support.test;

import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.Map;

/**
 * <b>Flyway 適用済みの実スキーマ</b>に対して起動する統合テストの共通基底。
 *
 * <p>{@code AbstractMySqlIntegrationTest} は {@code ddl-auto=create}・Flyway 無効のため、Entity と migration の
 * 列不一致を検出できない。本基底は {@code spring.flyway.enabled=true} / {@code ddl-auto=none} に上書きする。</p>
 *
 * <p>構成キーを増やさないため、Flyway 実スキーマ系 IT の properties・MockMvc 自動構成・Redis モックは
 * 本基底に集約する（ContextOverrideCensusGuardTest の distinct key ラチェット対策。
 * docs/conventions/backend/31-ci-shard-weighting.md 参照）。派生クラスで properties や
 * {@code @MockitoBean} を足すと別構成キーになるので、足さないこと。</p>
 *
 * <p>実 JDBC の観測・保持が要る並行試験は {@link SwitchableSqlObservation} で接続を観測する（Hikari を常に薄い委譲で包み、
 * 観測者を入れない間は素通し）。専用の {@code @Import} を足さないこと。</p>
 *
 * <p>機能フラグ {@code feature.shift-budget.enabled} は test プロファイルの yml で true。
 * {@code --log_bin_trust_function_creators=1} は Flyway の TRIGGER 作成権限のために必要。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK, properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=none"
})
@AutoConfigureMockMvc
@Import(SwitchableSqlObservation.Configuration.class)
@ActiveProfiles("test")
@Testcontainers
@EnabledIf("com.mannschaft.app.support.test.AbstractFlywaySchemaIntegrationTest#isDockerAvailable")
public abstract class AbstractFlywaySchemaIntegrationTest {

    @SuppressWarnings("resource")
    protected static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("mannschaft_flyway_schema")
            .withUsername("test")
            .withPassword("test")
            .withTmpFs(Map.of("/var/lib/mysql", "rw"))
            .withCommand("--log_bin_trust_function_creators=1");

    static {
        if (isDockerAvailable()) {
            MYSQL.start();
        }
    }

    /** Redis は外部依存のためモック化。 */
    @MockitoBean
    protected org.springframework.data.redis.core.StringRedisTemplate redisTemplate;

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
    }

    public static boolean isDockerAvailable() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        } catch (Exception e) {
            return false;
        }
    }
}
