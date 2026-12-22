package com.mannschaft.app.shift.migration;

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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CMP-260903-0659: {@code shift_schedules} の {@code status = 'PUBLISHED' ⇒ published_at IS NOT NULL}
 * を保証する CHECK 制約（V280.20261204045934）と、その前段の違反行の是正を実 MySQL/Flyway で固定する。
 *
 * <p>歴史スキーマへ違反行を投入するため、現在の Entity ではなく SQL でフィクスチャを作る
 *（Entity は永続化前検査でこの形を拒否する）。</p>
 */
@EnabledIf("com.mannschaft.app.shift.migration.FlywayExistingDataShiftScheduleSetNullFkMigrationTest#isDockerAvailable")
@DisplayName("Flyway 既存データ shift_schedules.published_at 整合 CHECK（V280）番人テスト")
class FlywayExistingDataShiftSchedulePublishedAtCheckMigrationTest {

    private static final String BEFORE_CHECK = "279.20261203043714";
    private static final String CHECK = "280.20261204045934";

    @SuppressWarnings("resource")
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("shift_published_at_check").withUsername("test").withPassword("test")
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
    @DisplayName("違反行は status を保ったまま published_at を updated_at で補い、以後は CHECK が違反を拒否する")
    void 違反行を是正してから制約を張る() throws Exception {
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion(BEFORE_CHECK)).load().migrate();

        Map<Long, String[]> before = new LinkedHashMap<>();
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                    INSERT INTO shift_schedules
                      (id, team_id, title, period_type, start_date, end_date, status,
                       published_at, published_by, created_at, updated_at, deleted_at)
                    VALUES
                      (960001, 960001, '公開・日時なし', 'WEEKLY', '2026-01-01', '2026-01-07', 'PUBLISHED',
                       NULL, NULL, '2025-12-01 01:00:00', '2025-12-15 02:03:04', NULL),
                      (960002, 960001, '公開・日時なし・削除済み', 'WEEKLY', '2026-01-01', '2026-01-07', 'PUBLISHED',
                       NULL, NULL, '2025-12-01 01:00:00', '2025-12-16 03:04:05', '2026-01-10 00:00:00'),
                      (960003, 960001, '公開・日時あり', 'WEEKLY', '2026-01-01', '2026-01-07', 'PUBLISHED',
                       '2025-12-20 09:00:00', 960009, '2025-12-01 01:00:00', '2025-12-21 00:00:00', NULL),
                      (960004, 960001, '直アーカイブ', 'WEEKLY', '2026-01-01', '2026-01-07', 'ARCHIVED',
                       NULL, NULL, '2025-12-01 01:00:00', '2025-12-22 00:00:00', NULL),
                      (960005, 960001, '公開後アーカイブ', 'WEEKLY', '2026-01-01', '2026-01-07', 'ARCHIVED',
                       '2025-12-23 09:00:00', 960009, '2025-12-01 01:00:00', '2025-12-24 00:00:00', NULL),
                      (960006, 960001, '下書き', 'WEEKLY', '2026-01-01', '2026-01-07', 'DRAFT',
                       NULL, NULL, '2025-12-01 01:00:00', '2025-12-25 00:00:00', NULL)
                    """);
            before.putAll(snapshot(statement));
        }

        Flyway check = Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration").target(MigrationVersion.fromVersion(CHECK)).load();
        assertThat(check.migrate().success).isTrue();

        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            Map<Long, String[]> after = snapshot(statement);

            // 是正: PUBLISHED かつ published_at NULL は、status を変えずに updated_at で補う（論理削除済みも含む）。
            for (long id : new long[] {960001L, 960002L}) {
                assertThat(after.get(id)[0]).as("status は維持").isEqualTo("PUBLISHED");
                assertThat(after.get(id)[1]).as("published_at は是正前の updated_at").isEqualTo(before.get(id)[3]);
                assertThat(after.get(id)[2]).as("published_by は不明のまま").isNull();
                assertThat(after.get(id)[3]).as("updated_at は是正で動かない").isEqualTo(before.get(id)[3]);
                assertThat(after.get(id)[4]).as("version も動かない").isEqualTo(before.get(id)[4]);
            }
            // 違反でない行は一切変えない（ARCHIVED + NULL は fail-closed の手がかりなので補わない）。
            for (long id : new long[] {960003L, 960004L, 960005L, 960006L}) {
                assertThat(after.get(id)).as("id=" + id + " は不変").containsExactly(before.get(id));
            }

            try (ResultSet constraint = statement.executeQuery("""
                    SELECT cc.check_clause
                    FROM information_schema.table_constraints tc
                    JOIN information_schema.check_constraints cc
                      ON cc.constraint_schema = tc.constraint_schema AND cc.constraint_name = tc.constraint_name
                    WHERE tc.table_schema = DATABASE() AND tc.table_name = 'shift_schedules'
                      AND tc.constraint_name = 'chk_shift_schedules_published_at' AND tc.enforced = 'YES'
                    """)) {
                assertThat(constraint.next()).as("CHECK 制約が有効").isTrue();
            }

            // 以後: PUBLISHED かつ published_at NULL は INSERT / UPDATE とも拒否される（MySQL 3819）。
            assertThatThrownBy(() -> statement.executeUpdate("""
                    INSERT INTO shift_schedules (team_id, title, start_date, end_date, status)
                    VALUES (960001, '違反INSERT', '2026-02-01', '2026-02-07', 'PUBLISHED')
                    """))
                    .isInstanceOf(SQLException.class)
                    .satisfies(e -> assertThat(((SQLException) e).getErrorCode()).isEqualTo(3819));
            assertThatThrownBy(() -> statement.executeUpdate(
                    "UPDATE shift_schedules SET status = 'PUBLISHED' WHERE id = 960006"))
                    .isInstanceOf(SQLException.class)
                    .satisfies(e -> assertThat(((SQLException) e).getErrorCode()).isEqualTo(3819));
            assertThatThrownBy(() -> statement.executeUpdate(
                    "UPDATE shift_schedules SET published_at = NULL WHERE id = 960003"))
                    .isInstanceOf(SQLException.class)
                    .satisfies(e -> assertThat(((SQLException) e).getErrorCode()).isEqualTo(3819));

            // 片方向: PUBLISHED 以外は published_at の有無を問わない。
            assertThat(statement.executeUpdate("""
                    INSERT INTO shift_schedules (team_id, title, start_date, end_date, status, published_at)
                    VALUES (960001, 'アーカイブ・日時なし', '2026-02-01', '2026-02-07', 'ARCHIVED', NULL),
                           (960001, '調整中・日時あり', '2026-02-01', '2026-02-07', 'ADJUSTING', '2026-01-20 09:00:00')
                    """)).isEqualTo(2);
            assertThat(statement.executeUpdate(
                    "UPDATE shift_schedules SET status = 'ARCHIVED' WHERE id = 960003")).isEqualTo(1);
        }

        Flyway latest = Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration").load();
        assertThat(latest.migrate().success).isTrue();
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }

    /** id → [status, published_at, published_by, updated_at, version, deleted_at, title]。 */
    private static Map<Long, String[]> snapshot(Statement statement) throws SQLException {
        Map<Long, String[]> rows = new LinkedHashMap<>();
        try (ResultSet rs = statement.executeQuery("""
                SELECT id, status, published_at, published_by, updated_at, version, deleted_at, title
                FROM shift_schedules WHERE id BETWEEN 960001 AND 960006 ORDER BY id
                """)) {
            while (rs.next()) {
                rows.put(rs.getLong("id"), new String[] {
                        rs.getString("status"), rs.getString("published_at"), rs.getString("published_by"),
                        rs.getString("updated_at"), rs.getString("version"), rs.getString("deleted_at"),
                        rs.getString("title")});
            }
        }
        return rows;
    }
}
