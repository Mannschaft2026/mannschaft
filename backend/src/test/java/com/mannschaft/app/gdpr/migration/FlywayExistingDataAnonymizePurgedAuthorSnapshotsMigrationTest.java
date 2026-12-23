package com.mannschaft.app.gdpr.migration;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIf;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MySQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261217-1530 AC-10: 救済 migration（{@code V{次の major}.{yyyyMMddHHmmss}__anonymize_purged_author_real_name_snapshots.sql}）の
 * 既存データ試練。
 *
 * <p>これまで 30 日後の強匿名化で本名の写しを消していなかったため、すでに users から物理削除された作者の
 * {@code author_real_name_snapshot} が残っている。救済 migration はそれを「退会済みユーザー」に上書きし、
 * 名義切替ログの {@code changed_by} が users に存在しなければ NULL にする（列は NULL 可へ変える）。</p>
 *
 * <ul>
 *   <li>対象: users に存在しない作者の blog_posts（author_id）・timeline_posts（user_id）・events（created_by）・
 *       public_post_comments（author_id）。論理削除済みの行も対象</li>
 *   <li>対象外: 存命者・退会受付済み（users 行が残る）者の本名、作者 NULL の行、本名が元々 NULL の行</li>
 *   <li>作者 ID（孤児 ID）とほかの列（updated_at を含む）は変えない</li>
 * </ul>
 *
 * <p>採番に依存しないよう、migration は説明部 {@code anonymize_purged_author_real_name_snapshots} で探し、その直前の版まで
 * 適用して既存行を置いてから残りを適用する（{@code FlywayEffortRecordsTablesMigrationTest} と同じ流儀）。
 * 既存行の土台は information_schema から必須列を埋める（列追加に追従するため）。外部キー検査はシードの接続でだけ切る。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIf("com.mannschaft.app.gdpr.migration.FlywayExistingDataAnonymizePurgedAuthorSnapshotsMigrationTest#isDockerAvailable")
@DisplayName("Flyway 既存データ 退会済み作者の本名写しの救済匿名化（AC-10）")
class FlywayExistingDataAnonymizePurgedAuthorSnapshotsMigrationTest {

    private static final String DESCRIPTION_SUFFIX = "__anonymize_purged_author_real_name_snapshots.sql";
    private static final String ANON = "退会済みユーザー";

    @SuppressWarnings("resource")
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("mannschaft_purged_snapshot")
            .withUsername("test")
            .withPassword("test")
            .withTmpFs(Map.of("/var/lib/mysql", "rw"))
            .withCommand("--log_bin_trust_function_creators=1");

    private final AtomicLong seq = new AtomicLong();

    public static boolean isDockerAvailable() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        } catch (Exception e) {
            return false;
        }
    }

    @BeforeAll
    void start() {
        MYSQL.start();
    }

    @AfterAll
    void stop() {
        MYSQL.stop();
    }

    /** 表・作者列・行の鍵と、期待（ANON になる／変わらない）。 */
    private record Seeded(String table, String authorColumn, Object id, boolean expectAnonymized) {
    }

    private record ChangeLog(String table, Object id, boolean expectNull) {
    }

    @Test
    @DisplayName("users に存在しない作者の本名写しだけが「退会済みユーザー」になり、存命・退会受付済み・作者 NULL・本名 NULL は不変、"
            + "論理削除済みも対象、作者 ID と他列（updated_at 含む）は不変、changed_by は users に無ければ NULL")
    void 救済migrationは物理削除済み作者の本名写しだけを匿名化する() throws Exception {
        MigrationVersion previous = versionBeforeRescueMigration();
        flyway().target(previous).load().migrate();

        List<Seeded> seeded = new ArrayList<>();
        List<ChangeLog> logs = new ArrayList<>();
        Map<String, Map<String, Object>> before = new LinkedHashMap<>();
        Map<String, Map<String, Object>> logsBefore = new LinkedHashMap<>();
        try (Connection c = connection()) {
            try (Statement s = c.createStatement()) {
                s.execute("SET FOREIGN_KEY_CHECKS = 0");
            }
            long alive = (Long) insert(c, "users", Map.of("email", "alive-" + UUID.randomUUID() + "@example.com"));
            long withdrawn = (Long) insert(c, "users", Map.of("email", "wd-" + UUID.randomUUID() + "@example.com",
                    "deleted_at", "2026-11-01 00:00:00"));
            long purged = maxUserId(c) + 1_000_000L;
            assertThat(userExists(c, purged)).isFalse();

            for (String[] t : new String[][]{
                    {"blog_posts", "author_id"}, {"timeline_posts", "user_id"},
                    {"events", "created_by"}, {"public_post_comments", "author_id"}}) {
                String table = t[0];
                String author = t[1];
                seeded.add(new Seeded(table, author, insertPost(c, table, author, purged, "消えた 太郎", null), true));
                if (hasColumn(c, table, "deleted_at")) {
                    seeded.add(new Seeded(table, author,
                            insertPost(c, table, author, purged, "消えた 太郎", "2026-10-01 00:00:00"), true));
                }
                seeded.add(new Seeded(table, author, insertPost(c, table, author, alive, "生きてる 花子", null), false));
                seeded.add(new Seeded(table, author, insertPost(c, table, author, withdrawn, "退会受付 次郎", null), false));
                seeded.add(new Seeded(table, author, insertPost(c, table, author, purged, null, null), false));
                if (isNullable(c, table, author)) {
                    seeded.add(new Seeded(table, author, insertPost(c, table, author, null, "作者なし 三郎", null), false));
                }
            }
            for (String table : List.of("team_name_disclosure_change_logs", "organization_name_disclosure_change_logs")) {
                for (Object[] who : new Object[][]{{purged, true}, {alive, false}, {withdrawn, false}}) {
                    Object id = insert(c, table, Map.of("changed_by", who[0]));
                    logs.add(new ChangeLog(table, id, (Boolean) who[1]));
                }
            }
            for (Seeded s : seeded) {
                before.put(key(s.table(), s.id()), row(c, s.table(), s.id()));
            }
            for (ChangeLog l : logs) {
                logsBefore.put(key(l.table(), l.id()), row(c, l.table(), l.id()));
            }
        }

        assertThat(flyway().load().migrate().success).as("救済 migration を含む残りの適用").isTrue();

        try (Connection c = connection()) {
            for (Seeded s : seeded) {
                Map<String, Object> was = before.get(key(s.table(), s.id()));
                Map<String, Object> now = row(c, s.table(), s.id());
                String what = s.table() + " id=" + key(s.table(), s.id()) + " " + s.authorColumn() + "=" + was.get(s.authorColumn());
                if (s.expectAnonymized()) {
                    assertThat(now.get("author_real_name_snapshot")).as("匿名化: " + what).isEqualTo(ANON);
                } else {
                    assertThat(now.get("author_real_name_snapshot")).as("不変: " + what)
                            .isEqualTo(was.get("author_real_name_snapshot"));
                }
                assertThat(now.get(s.authorColumn())).as("作者 ID は孤児 ID のまま: " + what).isEqualTo(was.get(s.authorColumn()));
                Map<String, Object> nowRest = new LinkedHashMap<>(now);
                Map<String, Object> wasRest = new LinkedHashMap<>(was);
                nowRest.remove("author_real_name_snapshot");
                wasRest.remove("author_real_name_snapshot");
                assertThat(nowRest).as("他列（updated_at を含む）は不変: " + what).isEqualTo(wasRest);
            }
            for (String table : List.of("team_name_disclosure_change_logs", "organization_name_disclosure_change_logs")) {
                assertThat(isNullable(c, table, "changed_by")).as(table + ".changed_by は NULL 可").isTrue();
            }
            for (ChangeLog l : logs) {
                Map<String, Object> was = logsBefore.get(key(l.table(), l.id()));
                Map<String, Object> now = row(c, l.table(), l.id());
                if (l.expectNull()) {
                    assertThat(now.get("changed_by")).as(l.table() + " の物理削除済み changed_by は NULL").isNull();
                } else {
                    assertThat(now.get("changed_by")).as(l.table() + " の存命者の changed_by は不変")
                            .isEqualTo(was.get("changed_by"));
                }
                Map<String, Object> nowRest = new LinkedHashMap<>(now);
                Map<String, Object> wasRest = new LinkedHashMap<>(was);
                nowRest.remove("changed_by");
                wasRest.remove("changed_by");
                assertThat(nowRest).as(l.table() + " の他列は不変").isEqualTo(wasRest);
            }
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 土台
    // ═════════════════════════════════════════════════════════════════════

    private MigrationVersion versionBeforeRescueMigration() {
        MigrationInfo[] all = flyway().load().info().all();
        MigrationVersion previous = null;
        for (MigrationInfo info : all) {
            if (info.getScript().endsWith(DESCRIPTION_SUFFIX)) {
                assertThat(previous).as("救済 migration より前の版がある").isNotNull();
                return previous;
            }
            previous = info.getVersion();
        }
        throw new AssertionError("救済 migration（*" + DESCRIPTION_SUFFIX + "）が見つからない（未実装）");
    }

    private Object insertPost(Connection c, String table, String authorColumn, Long author, String snapshot,
                              String deletedAt) throws SQLException {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put(authorColumn, author);
        values.put("author_real_name_snapshot", snapshot);
        values.put("updated_at", "2020-01-02 03:04:05");
        if (deletedAt != null) {
            values.put("deleted_at", deletedAt);
        }
        if (table.equals("blog_posts")) {
            // chk_bp_scope（team / organization / user の XOR）を満たすチームの直接投稿にする
            values.put("team_id", 1L);
            values.put("organization_id", null);
            values.put("user_id", null);
        }
        if (!hasColumn(c, table, "updated_at")) {
            values.remove("updated_at");
        }
        return insert(c, table, values);
    }

    /** 必須列（NULL 不可・既定値なし・自動採番でない・生成列でない）を型に合った値で埋めて 1 行入れ、主キーを返す。 */
    private Object insert(Connection c, String table, Map<String, Object> given) throws SQLException {
        Map<String, Object> values = new LinkedHashMap<>(given);
        boolean autoIncrement = false;
        try (PreparedStatement ps = c.prepareStatement("SELECT COLUMN_NAME, DATA_TYPE, COLUMN_TYPE, IS_NULLABLE, "
                + "COLUMN_DEFAULT, EXTRA, CHARACTER_MAXIMUM_LENGTH FROM information_schema.COLUMNS "
                + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? ORDER BY ORDINAL_POSITION")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String column = rs.getString("COLUMN_NAME");
                    String extra = rs.getString("EXTRA").toLowerCase();
                    if (column.equals("id") && extra.contains("auto_increment")) {
                        autoIncrement = true;
                    }
                    if (values.containsKey(column) || extra.contains("auto_increment") || extra.contains("generated")
                            || "YES".equals(rs.getString("IS_NULLABLE")) || rs.getString("COLUMN_DEFAULT") != null) {
                        continue;
                    }
                    values.put(column, dummy(rs.getString("DATA_TYPE"), rs.getString("COLUMN_TYPE"),
                            rs.getLong("CHARACTER_MAXIMUM_LENGTH")));
                }
            }
        }
        values.entrySet().removeIf(e -> !hasColumnUnchecked(c, table, e.getKey()));
        String columns = String.join(", ", values.keySet().stream().map(k -> "`" + k + "`").toList());
        String marks = String.join(", ", values.keySet().stream().map(k -> "?").toList());
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO `" + table + "` (" + columns + ") VALUES (" + marks + ")",
                Statement.RETURN_GENERATED_KEYS)) {
            int i = 1;
            for (Object v : values.values()) {
                ps.setObject(i++, v);
            }
            ps.executeUpdate();
            if (autoIncrement) {
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    keys.next();
                    return keys.getLong(1);
                }
            }
        }
        return values.get("id");
    }

    private Object dummy(String dataType, String columnType, long maxLength) {
        long n = seq.incrementAndGet();
        return switch (dataType.toLowerCase()) {
            case "tinyint", "smallint", "mediumint", "int", "bigint" -> 1;
            case "decimal", "float", "double" -> 0;
            case "bit", "boolean" -> false;
            case "datetime", "timestamp" -> "2020-01-01 00:00:00";
            case "date" -> "2020-01-01";
            case "time" -> "00:00:00";
            case "year" -> 2020;
            case "json" -> "{}";
            case "enum", "set" -> columnType.substring(columnType.indexOf('\'') + 1,
                    columnType.indexOf('\'', columnType.indexOf('\'') + 1));
            case "binary", "varbinary", "blob", "tinyblob", "mediumblob", "longblob" -> {
                UUID u = UUID.randomUUID();
                yield java.nio.ByteBuffer.allocate(16).putLong(u.getMostSignificantBits())
                        .putLong(u.getLeastSignificantBits()).array();
            }
            default -> {
                String s = "s" + n + "-" + UUID.randomUUID().toString().replace("-", "");
                yield maxLength > 0 && s.length() > maxLength ? s.substring(s.length() - (int) maxLength) : s;
            }
        };
    }

    private Map<String, Object> row(Connection c, String table, Object id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT * FROM `" + table + "` WHERE id = ?")) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as(table + " の行が残る（物理削除しない）").isTrue();
                ResultSetMetaData md = rs.getMetaData();
                Map<String, Object> row = new LinkedHashMap<>();
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    Object v = rs.getObject(i);
                    row.put(md.getColumnLabel(i), v instanceof byte[] b ? HexFormat.of().formatHex(b) : v);
                }
                return row;
            }
        }
    }

    private static String key(String table, Object id) {
        return table + ":" + (id instanceof byte[] b ? HexFormat.of().formatHex(b) : String.valueOf(id));
    }

    private boolean hasColumn(Connection c, String table, String column) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM information_schema.COLUMNS "
                + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?")) {
            ps.setString(1, table);
            ps.setString(2, column);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1) > 0;
            }
        }
    }

    private boolean hasColumnUnchecked(Connection c, String table, String column) {
        try {
            return hasColumn(c, table, column);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private boolean isNullable(Connection c, String table, String column) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT IS_NULLABLE FROM information_schema.COLUMNS "
                + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?")) {
            ps.setString(1, table);
            ps.setString(2, column);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as(table + "." + column + " がある").isTrue();
                return "YES".equals(rs.getString(1));
            }
        }
    }

    private long maxUserId(Connection c) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT COALESCE(MAX(id), 0) FROM users")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private boolean userExists(Connection c, long id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM users WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1) > 0;
            }
        }
    }

    private static FluentConfiguration flyway() {
        return Flyway.configure()
                .dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration");
    }

    private static Connection connection() throws SQLException {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }
}
