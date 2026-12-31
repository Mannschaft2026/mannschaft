package com.mannschaft.app.notification.migration;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.containers.MySQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261231-2120: 通知の行（{@code notifications.snoozed_until}）に残る未来のスヌーズを受信箱の状態
 * （{@code inbox_item_states}）へ移す migration（{@value #MIGRATION}）を、実 MySQL・Flyway で固定する（AC-12）。
 */
@EnabledIf("com.mannschaft.app.shift.migration.FlywayExistingDataShiftScheduleSetNullFkMigrationTest#isDockerAvailable")
@DisplayName("通知のスヌーズを受信箱の状態へ移す migration（CMP-261231-2120）")
class FlywayExistingDataNotificationSnoozeMoveMigrationTest {

    static final String MIGRATION = "db/migration/V318.20261231131642__move_notification_snooze_to_inbox_item_states.sql";

    private static final String BEFORE = "317.20261230123920";
    private static final String TARGET = "318.20261231131642";

    private static final String FUTURE = "2099-01-02 03:04:05";

    @SuppressWarnings("resource")
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("notification_snooze_move").withUsername("test").withPassword("test")
            .withTmpFs(Map.of("/var/lib/mysql", "rw"))
            .withCommand("--log_bin_trust_function_creators=1", "--default-time-zone=+09:00");

    @BeforeAll
    static void start() {
        MYSQL.start();
    }

    @AfterAll
    static void stop() {
        MYSQL.stop();
    }

    @Test
    @DisplayName("AC-12: UTC で未来のスヌーズだけを同じ時刻で移し、過去・未設定は移さず、既にある行は上書きしない。再実行しても同じ")
    void movesOnlyFutureSnoozes() throws Exception {
        migrateTo(BEFORE);
        try (Connection c = connection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO users (id, email, last_name, first_name, display_name, status, created_at, "
                    + "updated_at) VALUES (101, 'u101@example.com', 'x', 'y', 'u101', 'ACTIVE', UTC_TIMESTAMP(), "
                    + "UTC_TIMESTAMP())");
            notification(st, 1, "'" + FUTURE + "'");
            notification(st, 2, "UTC_TIMESTAMP() - INTERVAL 1 HOUR");
            notification(st, 3, "NULL");
            // 接続の時間帯が JST でも、UTC の壁時計として未来（1 時間後）なら移る
            notification(st, 4, "UTC_TIMESTAMP() + INTERVAL 1 HOUR");
            // 既に受信箱の状態がある通知（別の時刻でスヌーズ中・保管済み）は上書きしない
            notification(st, 5, "'" + FUTURE + "'");
            notification(st, 6, "'" + FUTURE + "'");
            st.execute("INSERT INTO inbox_item_states (id, user_id, source_type, source_id, snoozed_until, archived_at)"
                    + " VALUES (UUID_TO_BIN(UUID()), 101, 'NOTIFICATION', 5, '2098-01-01 00:00:00', NULL),"
                    + " (UUID_TO_BIN(UUID()), 101, 'NOTIFICATION', 6, NULL, '2026-01-01 00:00:00'),"
                    // 同じ ID でも種類が違う行は、移す妨げにならない
                    + " (UUID_TO_BIN(UUID()), 101, 'TODO_DUE', 1, NULL, '2026-01-01 00:00:00')");
        }

        migrateTo(TARGET);
        assertMoved();

        try (Connection c = connection()) {
            ScriptUtils.executeSqlScript(c, new ClassPathResource(MIGRATION));
        }
        assertMoved();
    }

    private static void assertMoved() throws SQLException {
        assertThat(rows("SELECT source_id, DATE_FORMAT(snoozed_until, '%Y-%m-%d %H:%i:%s'), "
                + "DATE_FORMAT(archived_at, '%Y-%m-%d %H:%i:%s'), snooze_notified_at FROM inbox_item_states "
                + "WHERE user_id = 101 AND source_type = 'NOTIFICATION' AND source_id <> 4 ORDER BY source_id"))
                .containsExactly(
                        "1|" + FUTURE + "|null|null",
                        "5|2098-01-01 00:00:00|null|null",
                        "6|null|2026-01-01 00:00:00|null");
        assertThat(rows("SELECT COUNT(*) FROM inbox_item_states s JOIN notifications n ON n.id = s.source_id "
                + "WHERE s.source_type = 'NOTIFICATION' AND s.source_id = 4 AND s.snoozed_until = n.snoozed_until"))
                .containsExactly("1");
        assertThat(rows("SELECT COUNT(*) FROM inbox_item_states WHERE user_id = 101")).containsExactly("5");
        // 書き込みの時刻も UTC の壁時計
        assertThat(rows("SELECT COUNT(*) FROM inbox_item_states WHERE source_id = 1 AND source_type = 'NOTIFICATION' "
                + "AND ABS(TIMESTAMPDIFF(MINUTE, created_at, UTC_TIMESTAMP())) < 30")).containsExactly("1");
    }

    private static void notification(Statement st, long id, String snoozedUntil) throws SQLException {
        st.execute("INSERT INTO notifications (id, user_id, notification_type, priority, title, body, source_type, "
                + "scope_type, is_read, snoozed_until, created_at) VALUES (" + id + ", 101, 'TEST', "
                + "'NORMAL', 't', 'b', 'SYSTEM', 'PERSONAL', 0, " + snoozedUntil
                + ", UTC_TIMESTAMP())");
    }

    private static List<String> rows(String sql) throws SQLException {
        try (Connection c = connection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            List<String> result = new ArrayList<>();
            int columns = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                List<String> cells = new ArrayList<>();
                for (int i = 1; i <= columns; i++) {
                    cells.add(rs.getString(i));
                }
                result.add(String.join("|", cells.stream().map(String::valueOf).toList()));
            }
            return result;
        }
    }

    private static void migrateTo(String version) {
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion(version)).load().migrate();
    }

    private static Connection connection() throws SQLException {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }
}
