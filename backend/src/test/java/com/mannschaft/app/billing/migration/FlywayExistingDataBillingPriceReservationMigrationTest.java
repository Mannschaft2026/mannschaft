package com.mannschaft.app.billing.migration;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MySQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIf("com.mannschaft.app.billing.migration.FlywayExistingDataBillingPriceReservationMigrationTest#isDockerAvailable")
class FlywayExistingDataBillingPriceReservationMigrationTest {

    private static final String PREVIOUS = "305.20261221003355";
    private static final String MULTIPLE_RESERVATIONS = "305.20261221101622";
    private static final String FIRST_START = "2040-01-01 00:00:00.123456";
    private static final String SECOND_START = "2040-02-01 00:00:00.654321";

    @SuppressWarnings("resource")
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("billing_price_reservation_migration")
            .withUsername("test").withPassword("test")
            .withTmpFs(Map.of("/var/lib/mysql", "rw"))
            .withCommand("--log_bin_trust_function_creators=1");

    public static boolean isDockerAvailable() {
        return DockerClientFactory.instance().isDockerAvailable();
    }

    @BeforeAll
    static void start() {
        MYSQL.start();
    }

    @AfterAll
    static void stop() {
        MYSQL.stop();
    }

    @Test
    void preservesExistingReservationAndEnforcesBothWriteContracts() throws SQLException {
        assertThat(migrateTo(PREVIOUS).migrate().success).isTrue();
        try (Connection connection = connect(); Statement sql = connection.createStatement()) {
            insertReservation(sql, 1, "SCHEDULED", FIRST_START, false);
            assertThatThrownBy(() -> insertReservation(sql, 2, "DRAFT", SECOND_START, false))
                    .isInstanceOf(SQLException.class).hasMessageContaining("uk_bpv_single_future");
        }

        Flyway transition = migrateTo(MULTIPLE_RESERVATIONS);
        assertThat(transition.migrate().migrationsExecuted).isEqualTo(1);

        try (Connection connection = connect(); Statement sql = connection.createStatement()) {
            try (var row = sql.executeQuery("""
                    SELECT status, multiple_future_allowed, future_reservation_key,
                           CAST(effective_from AS CHAR), CAST(future_start_key AS CHAR)
                    FROM billing_price_versions WHERE catalog_revision = 'v305-migration-test-1'
                    """)) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString(1)).isEqualTo("SCHEDULED");
                assertThat(row.getBoolean(2)).isFalse();
                assertThat(row.getString(3)).isEqualTo("PLAN|V305_MIGRATION_TEST|USER");
                assertThat(row.getString(4)).isEqualTo(FIRST_START);
                assertThat(row.getString(5)).isEqualTo(FIRST_START);
                assertThat(row.next()).isFalse();
            }

            assertThatThrownBy(() -> insertReservation(sql, 2, "DRAFT", SECOND_START, false))
                    .isInstanceOf(SQLException.class).hasMessageContaining("uk_bpv_single_future");
            insertReservation(sql, 2, "DRAFT", SECOND_START, true);
            assertThatThrownBy(() -> insertReservation(sql, 3, "DRAFT", FIRST_START, true))
                    .isInstanceOf(SQLException.class).hasMessageContaining("uk_bpv_future_start");

            try (var row = sql.executeQuery("""
                    SELECT multiple_future_allowed, future_reservation_key, CAST(future_start_key AS CHAR)
                    FROM billing_price_versions WHERE catalog_revision = 'v305-migration-test-2'
                    """)) {
                assertThat(row.next()).isTrue();
                assertThat(row.getBoolean(1)).isTrue();
                assertThat(row.getString(2)).isNull();
                assertThat(row.getString(3)).isEqualTo(SECOND_START);
            }
        }
        assertThat(transition.migrate().migrationsExecuted).isZero();
    }

    private static Flyway migrateTo(String version) {
        return Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion(version)).load();
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }

    private static void insertReservation(
            Statement sql, long revision, String status, String start, boolean optInToMultiple)
            throws SQLException {
        // 旧版が生成列や追加列を指定しないINSERTを再現する。
        String optInColumn = optInToMultiple ? ", multiple_future_allowed" : "";
        String optInValue = optInToMultiple ? ", TRUE" : "";
        try (var insert = sql.getConnection().prepareStatement("""
                INSERT INTO billing_price_versions
                    (id, product_kind, product_key, scope_kind, catalog_revision, revision_no,
                     status, effective_from, creation_source%s)
                VALUES (UUID_TO_BIN(UUID()), 'PLAN', 'V305_MIGRATION_TEST', 'USER', ?, ?, ?, ?,
                        'SYSTEM_BACKFILL'%s)
                """.formatted(optInColumn, optInValue))) {
            insert.setString(1, "v305-migration-test-" + revision);
            insert.setLong(2, revision);
            insert.setString(3, status);
            insert.setString(4, start);
            assertThat(insert.executeUpdate()).isEqualTo(1);
        }
    }
}
