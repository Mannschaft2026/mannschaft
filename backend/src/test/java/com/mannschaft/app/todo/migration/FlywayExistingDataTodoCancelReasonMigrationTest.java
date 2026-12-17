package com.mannschaft.app.todo.migration;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.testcontainers.containers.MySQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261203-1211 PR-1: {@code todos.cancel_reason}（システムによる取消の由来・V284.20261205063129）の追加を
 * 実 MySQL/Flyway で固定する。
 *
 * <ul>
 *   <li>列は {@code VARCHAR(32) NULL}・既定なし・{@code status} の直後</li>
 *   <li>既存の行（取消済みを含む）は埋め戻さない（NULL のまま。2026-12-05 マスター裁定）。他の列も変えない</li>
 *   <li>CHECK 制約は付けない（不変条件は Entity で守る。裁定）</li>
 * </ul>
 */
@EnabledIf("com.mannschaft.app.shift.migration.FlywayExistingDataShiftScheduleSetNullFkMigrationTest#isDockerAvailable")
@DisplayName("Flyway 既存データ todos.cancel_reason 追加（V284）番人テスト")
class FlywayExistingDataTodoCancelReasonMigrationTest {

    private static final String BEFORE = "283.20261204131313";
    private static final String ADD_CANCEL_REASON = "284.20261205063129";

    @SuppressWarnings("resource")
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("todo_cancel_reason").withUsername("test").withPassword("test")
            .withTmpFs(Map.of("/var/lib/mysql", "rw"))
            .withCommand("--log_bin_trust_function_creators=1");

    @BeforeAll
    static void start() {
        MYSQL.start();
    }

    @AfterAll
    static void stop() {
        MYSQL.stop();
    }

    @Test
    @DisplayName("列は VARCHAR(32) NULL で status の直後に足され、既存の取消済みを含む全行は NULL のまま他の列も変わらない")
    void 列を足して既存行は埋め戻さない() throws Exception {
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion(BEFORE)).load().migrate();

        Map<Long, String[]> before;
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                    INSERT INTO todos
                      (id, scope_type, scope_id, title, status, priority, linked_shift_slot_id, created_by,
                       created_at, updated_at, deleted_at)
                    VALUES (930001, 'PERSONAL', 930101, 'シフト勤務・アーカイブで取消済み', 'CANCELLED', 'MEDIUM', 930201, 930101,
                            '2026-01-01 00:00:00', '2026-01-02 03:04:05', NULL),
                           (930002, 'PERSONAL', 930101, '本人が取消済み', 'CANCELLED', 'MEDIUM', NULL, 930101,
                            '2026-01-01 00:00:00', '2026-01-03 03:04:05', NULL),
                           (930003, 'PERSONAL', 930101, '未完了', 'OPEN', 'MEDIUM', 930202, 930101,
                            '2026-01-01 00:00:00', '2026-01-04 03:04:05', NULL),
                           (930004, 'TEAM', 930301, '完了・削除済み', 'COMPLETED', 'HIGH', NULL, 930101,
                            '2026-01-01 00:00:00', '2026-01-05 03:04:05', '2026-01-06 00:00:00')
                    """);
            before = snapshot(statement);
        }

        Flyway add = Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration").target(MigrationVersion.fromVersion(ADD_CANCEL_REASON)).load();
        assertThat(add.migrate().success).isTrue();

        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            try (ResultSet column = statement.executeQuery("""
                    SELECT c.column_type, c.is_nullable, c.column_default,
                           (SELECT p.column_name FROM information_schema.columns p
                             WHERE p.table_schema = c.table_schema AND p.table_name = c.table_name
                               AND p.ordinal_position = c.ordinal_position - 1) AS previous_column
                    FROM information_schema.columns c
                    WHERE c.table_schema = DATABASE() AND c.table_name = 'todos' AND c.column_name = 'cancel_reason'
                    """)) {
                assertThat(column.next()).as("cancel_reason 列がある").isTrue();
                assertThat(column.getString("column_type")).isEqualTo("varchar(32)");
                assertThat(column.getString("is_nullable")).isEqualTo("YES");
                assertThat(column.getString("column_default")).as("既定なし").isNull();
                assertThat(column.getString("previous_column")).as("status の直後").isEqualTo("status");
            }

            try (ResultSet rs = statement.executeQuery(
                    "SELECT COUNT(*) FROM todos WHERE id BETWEEN 930001 AND 930004 AND cancel_reason IS NOT NULL")) {
                rs.next();
                assertThat(rs.getInt(1)).as("既存の行は埋め戻さない（取消済みも NULL のまま）").isZero();
            }
            assertThat(snapshot(statement)).as("既存の行の他の列は変えない")
                    .containsExactlyInAnyOrderEntriesOf(before);

            try (ResultSet check = statement.executeQuery("""
                    SELECT COUNT(*) FROM information_schema.check_constraints cc
                    JOIN information_schema.table_constraints tc
                      ON tc.constraint_schema = cc.constraint_schema AND tc.constraint_name = cc.constraint_name
                    WHERE tc.table_schema = DATABASE() AND tc.table_name = 'todos'
                      AND cc.check_clause LIKE '%cancel_reason%'
                    """)) {
                check.next();
                assertThat(check.getInt(1)).as("CHECK 制約は付けない").isZero();
            }

            assertThat(statement.executeUpdate(
                    "UPDATE todos SET cancel_reason = 'SHIFT_ARCHIVED' WHERE id = 930001")).isEqualTo(1);
        }

        Flyway latest = Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration").load();
        assertThat(latest.migrate().success).isTrue();
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }

    /** id → [scope_type, scope_id, title, status, priority, linked_shift_slot_id, updated_at, deleted_at]。 */
    private static Map<Long, String[]> snapshot(Statement statement) throws SQLException {
        Map<Long, String[]> rows = new LinkedHashMap<>();
        try (ResultSet rs = statement.executeQuery("""
                SELECT id, scope_type, scope_id, title, status, priority, linked_shift_slot_id, updated_at, deleted_at
                FROM todos WHERE id BETWEEN 930001 AND 930004 ORDER BY id
                """)) {
            while (rs.next()) {
                rows.put(rs.getLong("id"), new String[] {
                        rs.getString("scope_type"), rs.getString("scope_id"), rs.getString("title"),
                        rs.getString("status"), rs.getString("priority"), rs.getString("linked_shift_slot_id"),
                        rs.getString("updated_at"), rs.getString("deleted_at")});
            }
        }
        return rows;
    }
}
