package com.mannschaft.app.billing.migration;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MySQLContainer;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 開発・検証用 seed {@code backend/scripts/seed/dev-plan-price-bands.sql} を、開発 DB と同じ
 * <b>Flyway 適用済みスキーマ</b>（application.yml と同じ locations: migration + baseline）へ流し、
 * CHECK 制約・FK・税マスタ seed を実際に通ることを固定する。
 *
 * <p>Spring 統合テストの DB は {@code ddl-auto=create}（Hibernate 生成）で CHECK 制約も Flyway の
 * 税マスタ seed も無いため、そちらだけでは「開発 DB へ流したときに通るか」を保証できない。
 * 変更先候補（{@code changeablePlanKeys}）の算出は {@code DevPlanPriceBandSeedIT} が固定する。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIf("com.mannschaft.app.billing.migration.DevPlanPriceBandSeedFlywayIT#isDockerAvailable")
@DisplayName("開発用 seed: PLAN 仮価格帯を Flyway 適用済み DB へ投入できる")
class DevPlanPriceBandSeedFlywayIT {

    /** gradle test の作業ディレクトリは backend/。 */
    private static final Path SEED_SQL = Paths.get("scripts/seed/dev-plan-price-bands.sql");
    private static final String[] APP_LOCATIONS = {"classpath:db/migration", "classpath:db/migration-baseline"};

    @SuppressWarnings("resource")
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withUsername("test")
            .withPassword("test")
            .withTmpFs(Map.of("/var/lib/mysql", "rw"))
            .withCommand("--log_bin_trust_function_creators=1", "--character-set-server=utf8mb4",
                    "--collation-server=utf8mb4_0900_ai_ci", "--default-time-zone=+00:00");

    public static boolean isDockerAvailable() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        } catch (Exception e) {
            return false;
        }
    }

    private DriverManagerDataSource dataSource;

    @BeforeAll
    void migrate() {
        MYSQL.start();
        dataSource = new DriverManagerDataSource(MYSQL.getJdbcUrl(), "root", "test");
        Flyway.configure().dataSource(dataSource).locations(APP_LOCATIONS).outOfOrder(true).load().migrate();
    }

    @AfterAll
    void stop() {
        MYSQL.stop();
    }

    @Test
    @DisplayName("Flyway 適用直後は PLAN の band が0件（症状）で、seed 適用後は 6 revision / 18 band が ACTIVE・Stripe ref あり。再実行しても増えない")
    void seedAppliesOnFlywaySchemaAndIsIdempotent() throws SQLException {
        assertThat(count("SELECT COUNT(*) FROM billing_price_band_versions WHERE product_kind = 'PLAN'"))
                .as("Flyway の migration には PLAN の価格帯を入れない（本番の価格は本番構築で決める）").isZero();

        applySeed();
        applySeed();

        assertThat(count("SELECT COUNT(*) FROM billing_price_versions WHERE product_kind = 'PLAN'"
                + " AND catalog_revision = 'DEV-SEED-TENTATIVE' AND status = 'ACTIVE'")).isEqualTo(6);
        assertThat(count("SELECT COUNT(*) FROM billing_price_band_versions WHERE product_kind = 'PLAN'"
                + " AND status = 'ACTIVE' AND stripe_price_ref LIKE 'price\\_devseed\\_tentative\\_%'")).isEqualTo(18);
        assertThat(count("SELECT COUNT(DISTINCT product_key, scope_kind) FROM billing_price_band_versions"
                + " WHERE product_kind = 'PLAN' AND product_key IN ('BASIC','FULL')")).isEqualTo(6);
        assertThat(count("SELECT COUNT(*) FROM billing_price_band_versions WHERE product_kind = 'PLAN'"
                + " AND (amount_excluding_tax + tax_amount <> amount_including_tax"
                + "      OR JSON_EXTRACT(tax_master_snapshot, '$.stripeTaxCode') IS NULL)"))
                .as("税込 = 税抜 + 税額、snapshot は stripeTaxCode を持つ新形式").isZero();
    }

    private void applySeed() {
        ResourceDatabasePopulator populator = new ResourceDatabasePopulator(new FileSystemResource(SEED_SQL.toFile()));
        populator.setSqlScriptEncoding("UTF-8");
        populator.execute(dataSource);
    }

    private long count(String sql) throws SQLException {
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
