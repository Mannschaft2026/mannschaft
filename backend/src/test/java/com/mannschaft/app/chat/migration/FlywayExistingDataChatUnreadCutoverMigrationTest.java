package com.mannschaft.app.chat.migration;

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
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CMP-261113-0111 AC-6: 旧スキーマに本番 Flyway を適用して、追加DDLと旧 writer 排除を固定する。
 *
 * <p>金型は FlywayExistingDataShiftSchedulePublishedAtCheckMigrationTest。
 * 現在の Entity 生成DDLでは追加列・MySQL trigger の不足を検出できないため、歴史スキーマへ直接 SQL で
 * 既存行を準備する。ユーザーへのクロスドメインFKは既存 V62.011 で撤廃済みであり、会員IDは合成値。
 * 実環境切替や起動時の自動移行は実行せず、専用 Testcontainers 内だけで切替行を作る。</p>
 *
 * <p>disabled mode のDB契約は「切替行が空のまま、旧形式 INSERT/UPDATE が引き続き成功する」こと。
 * アプリの機能フラグ・旧プロセスの停止排出・切替サービスの再実行は別のサービス契約試験が担う。</p>
 */
@EnabledIf("com.mannschaft.app.shift.migration.FlywayExistingDataShiftScheduleSetNullFkMigrationTest#isDockerAvailable")
@DisplayName("チャット未読切替: 追加DDL・初期無効・旧writer拒否・Flyway再実行の実MySQL契約")
class FlywayExistingDataChatUnreadCutoverMigrationTest {

    private static final String BEFORE_UNREAD = "317.20261230123920";

    @SuppressWarnings("resource")
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("chat_unread_cutover_contract").withUsername("test").withPassword("test")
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
    @DisplayName("旧行を保持して追加DDLを適用し、切替前は旧形式許可、切替後は旧カウンターとNULL参加境界を拒否")
    void 旧writerを切替行の確定後だけ拒否し再実行でも境界を保持する() throws Exception {
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion(BEFORE_UNREAD)).load().migrate();
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            historicalFixture(statement);
        }

        Flyway latest = Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration").load();
        assertThat(latest.migrate().success).isTrue();
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            assertColumn(statement, "chat_channels", "unread_sequence", "NO", "0");
            assertColumn(statement, "chat_messages", "unread_sequence", "YES", null);
            assertColumn(statement, "chat_channel_members", "last_read_sequence", "YES", null);
            assertColumn(statement, "chat_unread_cutover", "id", "NO", null);
            assertColumn(statement, "chat_unread_cutover", "legacy_message_id_limit", "NO", null);
            assertThat(number(statement, "SELECT unread_sequence FROM chat_channels WHERE id=980001"))
                    .as("既存チャンネルの採番は NOT NULL DEFAULT 0").isZero();
            assertThat(number(statement, "SELECT COUNT(*) FROM chat_messages WHERE id=980001 AND unread_sequence IS NULL"))
                    .as("旧メッセージに新規採番を後付けしない").isEqualTo(1);
            assertThat(number(statement, "SELECT COUNT(*) FROM chat_channel_members WHERE id=980001 AND last_read_sequence IS NULL AND unread_count=4"))
                    .as("旧既読境界と保存カウンターを維持する").isEqualTo(1);
            assertDisabledCompatibility(statement);
        }

        assertThat(latest.migrate().migrationsExecuted).as("disabled のまま再適用しても新規実行しない").isZero();
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            assertThat(number(statement, "SELECT COUNT(*) FROM chat_unread_cutover"))
                    .as("migration 再適用でも切替を自動実行しない").isZero();
            assertThat(number(statement, "SELECT unread_count FROM chat_channel_members WHERE id=980001")).isEqualTo(5);
            activateWithPreexistingLegacySnapshot(statement);
            assertMessageSequenceUniqueness(statement);
            assertActiveWriterFence(statement);
            rejected(statement, "INSERT INTO chat_unread_cutover(id,legacy_message_id_limit) VALUES(2,999999)", "HY000");
            rejected(statement, "INSERT INTO chat_unread_cutover(id,legacy_message_id_limit) VALUES(1,999999)", "23000");
            assertCutoverBoundaryImmutable(statement);
        }

        assertThat(latest.migrate().migrationsExecuted).as("有効化後の再適用も副作用なし").isZero();
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            assertThat(number(statement, "SELECT COUNT(*) FROM chat_unread_cutover")).isEqualTo(1);
            assertThat(number(statement, "SELECT legacy_message_id_limit FROM chat_unread_cutover WHERE id=1"))
                    .as("再実行で現在の最大メッセージIDへ境界を動かさない").isEqualTo(980001);
            assertThat(number(statement, "SELECT MAX(id) FROM chat_messages")).isGreaterThan(980001);
            assertThat(number(statement, "SELECT unread_count FROM chat_channel_members WHERE id=980001"))
                    .as("旧上限は最初の既読後も凍結").isEqualTo(5);
            assertActiveWriterFence(statement);
            assertCutoverBoundaryImmutable(statement);
        }
    }

    private static void historicalFixture(Statement statement) throws SQLException {
        statement.executeUpdate("INSERT INTO chat_channels(id,channel_type,name) VALUES(980001,'GROUP_DM','旧部屋'),(980002,'GROUP_DM','別部屋')");
        statement.executeUpdate("INSERT INTO chat_messages(id,channel_id,body) VALUES(980001,980001,'旧投稿')");
        statement.executeUpdate("INSERT INTO chat_channel_members(id,channel_id,user_id,unread_count) VALUES(980001,980001,980001,4)");
    }

    private static void assertDisabledCompatibility(Statement statement) throws SQLException {
        assertThat(number(statement, "SELECT COUNT(*) FROM chat_unread_cutover"))
                .as("chat_unread_cutover は初期空、schema 追加だけでは有効化しない").isZero();
        assertThat(statement.executeUpdate("UPDATE chat_channel_members SET unread_count=unread_count+1 WHERE id=980001"))
                .as("切替前の旧加算は許可").isEqualTo(1);
        assertThat(statement.executeUpdate("INSERT INTO chat_channel_members(id,channel_id,user_id) VALUES(980002,980001,980002)"))
                .as("切替前の旧参加形式は NULL 境界でも許可").isEqualTo(1);
        assertThat(number(statement, "SELECT COUNT(*) FROM chat_channel_members WHERE id=980002 AND last_read_sequence IS NULL"))
                .isEqualTo(1);
        assertThat(statement.executeUpdate("UPDATE chat_channel_members SET unread_count=1 WHERE id=980002"))
                .as("切替前の旧カウンター更新を維持").isEqualTo(1);
        assertThat(statement.executeUpdate("UPDATE chat_channel_members SET unread_count=0,last_read_at=NOW() WHERE id=980002"))
                .as("切替前の旧既読リセットも許可").isEqualTo(1);
    }

    /** 古いRR snapshotが切替行を見なくても、triggerのcurrent readは確定済みmarkerを見て拒否する。 */
    private static void activateWithPreexistingLegacySnapshot(Statement markerWriter) throws SQLException {
        try (Connection legacyWriter = connect()) {
            legacyWriter.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            legacyWriter.setAutoCommit(false);
            try (Statement oldStatement = legacyWriter.createStatement()) {
                assertThat(number(oldStatement, "SELECT COUNT(*) FROM chat_unread_cutover"))
                        .as("旧writerは別接続で切替前の空状態をconsistent readし、RR snapshotを固定").isZero();
                assertThat(number(oldStatement, "SELECT unread_count FROM chat_channel_members WHERE id=980001"))
                        .as("旧writerの事前snapshotでも保存カウンター5").isEqualTo(5);
                assertThat(markerWriter.getConnection().getAutoCommit())
                        .as("markerは別接続のautocommitで確定させる").isTrue();
                assertThat(markerWriter.executeUpdate("INSERT INTO chat_unread_cutover(id,legacy_message_id_limit) VALUES(1,980001)"))
                        .as("他接続でmarkerをコミット").isEqualTo(1);
                assertThat(number(oldStatement, "SELECT COUNT(*) FROM chat_unread_cutover"))
                        .as("同じ旧writerのconsistent readは引き続きmarkerを見ない").isZero();
                oldStatement.setQueryTimeout(10);
                rejected(oldStatement, "UPDATE chat_channel_members SET unread_count=unread_count+1 WHERE id=980001", "45000");
            } finally {
                legacyWriter.rollback();
            }
        }
        assertThat(number(markerWriter, "SELECT unread_count FROM chat_channel_members WHERE id=980001"))
                .as("旧writerの拒否とrollback後も凍結前の上限5を保持").isEqualTo(5);
        assertThat(number(markerWriter, "SELECT legacy_message_id_limit FROM chat_unread_cutover WHERE id=1"))
                .as("旧writerのrollbackは他接続で確定したmarkerを取り消さない").isEqualTo(980001);
    }

    private static void assertMessageSequenceUniqueness(Statement statement) throws SQLException {
        assertThat(statement.executeUpdate("INSERT INTO chat_messages(id,channel_id,body,unread_sequence) VALUES(980002,980001,'対象外1',NULL),(980003,980001,'対象外2',NULL)"))
                .as("同チャンネルに複数NULLを保持できる").isEqualTo(2);
        statement.executeUpdate("INSERT INTO chat_messages(id,channel_id,body,unread_sequence) VALUES(980004,980001,'採番1',7)");
        rejected(statement, "INSERT INTO chat_messages(id,channel_id,body,unread_sequence) VALUES(980005,980001,'重複',7)", "23000");
        assertThat(statement.executeUpdate("INSERT INTO chat_messages(id,channel_id,body,unread_sequence) VALUES(980006,980002,'別チャンネル',7)"))
                .as("UNIQUE(channel_id,unread_sequence) はチャンネルごとの一意性").isEqualTo(1);
    }

    private static void assertActiveWriterFence(Statement statement) throws SQLException {
        rejected(statement, "UPDATE chat_channel_members SET unread_count=unread_count+1 WHERE id=980001", "45000");
        rejected(statement, "UPDATE chat_channel_members SET unread_count=0,last_read_at=NOW() WHERE id=980001", "45000");
        rejected(statement, "INSERT INTO chat_channel_members(id,channel_id,user_id) VALUES(980010,980001,980010)", "45000");
        rejected(statement, "INSERT INTO chat_channel_members(id,channel_id,user_id,last_read_sequence) VALUES(980011,980001,980011,NULL)", "45000");
        assertThat(number(statement, "SELECT unread_count FROM chat_channel_members WHERE id=980001"))
                .as("拒否された旧加算・リセットで保存上限を変えない").isEqualTo(5);
        // 同じ検証を再実行してもよいように専用行を後始末する。
        assertThat(statement.executeUpdate("INSERT INTO chat_channel_members(id,channel_id,user_id,last_read_sequence) VALUES(980012,980001,980012,0)"))
                .as("新規参加の境界0は NULL と区別して許可").isEqualTo(1);
        statement.executeUpdate("DELETE FROM chat_channel_members WHERE id=980012");
        statement.executeUpdate("UPDATE chat_channel_members SET last_read_sequence=7,last_read_at='2026-12-30 12:00:00' WHERE id=980001");
        statement.executeUpdate("UPDATE chat_channel_members SET is_muted=TRUE WHERE id=980001");
        assertThat(number(statement, "SELECT last_read_sequence FROM chat_channel_members WHERE id=980001"))
                .as("新版の既読と設定更新は凍結カウンターを書き換えず許可").isEqualTo(7);
    }

    private static void assertCutoverBoundaryImmutable(Statement statement) throws SQLException {
        rejected(statement, "UPDATE chat_unread_cutover SET legacy_message_id_limit=999999 WHERE id=1", "45000");
        rejected(statement, "DELETE FROM chat_unread_cutover WHERE id=1", "45000");
        rejected(statement, "INSERT INTO chat_unread_cutover(id,legacy_message_id_limit) VALUES(1,999999) "
                + "ON DUPLICATE KEY UPDATE legacy_message_id_limit=VALUES(legacy_message_id_limit)", "45000");
        // JDBC の affected-rows 設定によって0/1が変わるため、成功と最終値で冪等性を検査する。
        statement.executeUpdate("UPDATE chat_unread_cutover SET legacy_message_id_limit=980001 WHERE id=1");
        statement.executeUpdate("INSERT INTO chat_unread_cutover(id,legacy_message_id_limit) VALUES(1,980001) "
                + "ON DUPLICATE KEY UPDATE legacy_message_id_limit=VALUES(legacy_message_id_limit)");
        assertThat(number(statement, "SELECT COUNT(*) FROM chat_unread_cutover"))
                .as("削除で切替を無効化できず、同じ境界の再実行は1行を維持").isEqualTo(1);
        assertThat(number(statement, "SELECT legacy_message_id_limit FROM chat_unread_cutover WHERE id=1"))
                .as("上限差し替え・削除・異なる上限のupsertを拒否し、同じ上限は許可").isEqualTo(980001);
    }

    private static void assertColumn(Statement statement, String table, String column, String nullable, String defaultValue)
            throws SQLException {
        try (ResultSet row = statement.executeQuery("SELECT DATA_TYPE,IS_NULLABLE,COLUMN_DEFAULT FROM information_schema.COLUMNS "
                + "WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='" + table + "' AND COLUMN_NAME='" + column + "'")) {
            assertThat(row.next()).as(table + "." + column + " が Flyway 実スキーマに存在").isTrue();
            assertThat(row.getString("DATA_TYPE")).isEqualTo(column.equals("id") ? "tinyint" : "bigint");
            assertThat(row.getString("IS_NULLABLE")).isEqualTo(nullable);
            assertThat(row.getString("COLUMN_DEFAULT")).isEqualTo(defaultValue);
        }
    }

    private static void rejected(Statement statement, String sql, String sqlState) {
        assertThatThrownBy(() -> statement.executeUpdate(sql)).as("DB が拒否: " + sql)
                .isInstanceOf(SQLException.class)
                .satisfies(error -> assertThat(((SQLException) error).getSQLState()).isEqualTo(sqlState));
    }

    private static long number(Statement statement, String sql) throws SQLException {
        try (ResultSet result = statement.executeQuery(sql)) {
            assertThat(result.next()).as(sql).isTrue();
            return result.getLong(1);
        }
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }
}
