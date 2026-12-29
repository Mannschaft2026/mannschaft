package com.mannschaft.app.admin.migration;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.testcontainers.containers.MySQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 稼働モードを入れる移行（CMP-261224-2207、V310）で、以前から ACTIVE の予定が「実施中」と扱われないことを、
 * 移行直前のスキーマに置いた既存行を実 Flyway で移行して確かめる。
 */
@DisplayName("稼働モード: 以前から ACTIVE の予定の移行")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class FlywayExistingDataMaintenanceScheduleCompletionMigrationTest {

    private static final String BEFORE = "309.20261224133512";
    /** 状態を除く全列。移行で変わってはならない。 */
    private static final String OTHER_COLUMNS =
            "CONCAT_WS('|', title, IFNULL(message, '(NULL)'), mode, starts_at, ends_at, created_by, created_at)";

    @Test
    @DisplayName("ACTIVE だけが COMPLETED になり、ほかの予定は変わらず、稼働モードは NORMAL のまま")
    void ACTIVEだけが完了になり稼働モードはNORMALのまま() throws Exception {
        try (var mysql = new MySQLContainer<>("mysql:8.0").withDatabaseName("maintenance_schedule_migration")
                .withUsername("test").withPassword("test").withTmpFs(Map.of("/var/lib/mysql", "rw"))
                .withCommand("--log_bin_trust_function_creators=1")) {
            mysql.start();
            assertThat(flyway(mysql, BEFORE).migrate().success).isTrue();
            Map<String, String> others;
            Map<String, String> updatedAt;
            try (Connection connection = connect(mysql)) {
                try (var insert = connection.prepareStatement("INSERT INTO maintenance_schedules "
                        + "(title, message, mode, starts_at, ends_at, status, created_by, created_at, updated_at) VALUES "
                        + "(?, NULL, 'MAINTENANCE', '2026-10-01 02:00:00', '2026-10-01 04:00:00', ?, 1, "
                        + "'2026-09-01 00:00:00', '2026-09-02 00:00:00')")) {
                    for (String status : new String[] {"ACTIVE", "SCHEDULED", "COMPLETED", "CANCELLED"}) {
                        insert.setString(1, "移行前" + status);
                        insert.setString(2, status);
                        insert.executeUpdate();
                    }
                }
                others = byTitle(connection, OTHER_COLUMNS);
                updatedAt = byTitle(connection, "updated_at");
                assertThat(others).hasSize(4);
            }

            assertThat(flyway(mysql, null).migrate().success).isTrue();

            try (Connection connection = connect(mysql)) {
                assertThat(byTitle(connection, "status")).containsExactlyInAnyOrderEntriesOf(Map.of(
                        "移行前ACTIVE", "COMPLETED", "移行前SCHEDULED", "SCHEDULED",
                        "移行前COMPLETED", "COMPLETED", "移行前CANCELLED", "CANCELLED"));
                assertThat(byTitle(connection, OTHER_COLUMNS)).isEqualTo(others);
                updatedAt.remove("移行前ACTIVE");
                assertThat(byTitle(connection, "updated_at")).as("対象外の行は更新もしない").containsAllEntriesOf(updatedAt);
                try (var query = connection.createStatement(); var rows = query.executeQuery(
                        "SELECT mode, schedule_id FROM maintenance_mode_state")) {
                    assertThat(rows.next()).as("状態の行がある").isTrue();
                    assertThat(rows.getString("mode")).isEqualTo("NORMAL");
                    assertThat(rows.getObject("schedule_id")).isNull();
                    assertThat(rows.next()).as("状態の行は1つだけ").isFalse();
                }
            }
        }
    }

    private static Flyway flyway(MySQLContainer<?> mysql, String target) {
        var config = Flyway.configure().dataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword())
                .locations("classpath:db/migration").outOfOrder(false);
        return (target == null ? config : config.target(target)).load();
    }

    private static Connection connect(MySQLContainer<?> mysql) throws SQLException {
        return DriverManager.getConnection(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
    }

    private static Map<String, String> byTitle(Connection connection, String expression) throws SQLException {
        Map<String, String> values = new LinkedHashMap<>();
        try (var query = connection.createStatement(); var rows = query.executeQuery(
                "SELECT title, " + expression + " FROM maintenance_schedules ORDER BY id")) {
            while (rows.next()) {
                values.put(rows.getString(1), rows.getString(2));
            }
        }
        return values;
    }
}
