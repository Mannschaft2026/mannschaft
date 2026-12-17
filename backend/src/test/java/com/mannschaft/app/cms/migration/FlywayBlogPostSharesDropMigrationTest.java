package com.mannschaft.app.cms.migration;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.output.MigrateResult;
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
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CMP-261216-1649 AC-60b・60c・60c-2: 共有の表 {@code blog_post_shares} の DROP を<b>実 Flyway migration</b>で検証する（試練）。
 *
 * <p>IT のスキーマは test プロファイルの {@code ddl-auto=create}（Entity 由来）なので、Entity を消せば IT の DB から表は
 * 消えるが、それでは「Flyway 適用後のスキーマ」を確かめたことにならない。そのため fresh な MySQL 8.0 に全 migration を流して
 * 確かめる（{@code FlywayRegistrationPendingInvitesMigrationTest} と同じ型）。版番号は並行 PR で採り直すことがあるので、
 * 対象は説明名 {@code __drop_blog_post_shares.sql} で探し、ファイル名（版）を固定しない。</p>
 *
 * <p>コンテナは 3 つに分ける（互いの手順が干渉しないように）:</p>
 * <ul>
 *   <li>{@link #FRESH}: AC-60b（全 migration の後に表・索引・制約が残らない。再実行は 0 件）。DROP の直前で止めて
 *       共有が 0 行であることを確かめてから残りを流すので、AC-60c の「0 行でも通る」も兼ねる。</li>
 *   <li>{@link #WITH_ROWS}: AC-60c（共有の行が 3 行あっても通り、親の {@code blog_posts} を巻き込まない）。</li>
 *   <li>{@link #MISSING_TABLE}: AC-60c-2（表を手で消してから流すと失敗し、成功扱いにならない。{@code IF EXISTS} を
 *       付けた実装はここで落ちる）。</li>
 * </ul>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIf("com.mannschaft.app.cms.migration.FlywayBlogPostSharesDropMigrationTest#isDockerAvailable")
@DisplayName("CMP-261216-1649 AC-60b・60c・60c-2 blog_post_shares の DROP の migration（試練）")
class FlywayBlogPostSharesDropMigrationTest {

    private static final String TABLE = "blog_post_shares";
    private static final String SCRIPT_SUFFIX = "__drop_blog_post_shares.sql";
    /** DROP で一緒に消える外部キー・一意キー・索引・CHECK（B276 の baseline 2309〜2324 行の定義）。 */
    private static final List<String> SHARE_OBJECTS = List.of("fk_bps_post", "uq_bps_post_team", "uq_bps_post_org",
            "idx_bps_team", "idx_bps_org", "idx_bps_shared_by", "chk_blog_share_scope");
    /** ON UPDATE CURRENT_TIMESTAMP で動いたら分かるよう、過去の固定値を入れる。 */
    private static final String FIXED_UPDATED_AT = "2026-01-02 03:04:05";
    private static final String FIXED_DELETED_AT = "2026-02-03 04:05:06";

    private static final MySQLContainer<?> FRESH = container("mannschaft_bps_drop_fresh");
    private static final MySQLContainer<?> WITH_ROWS = container("mannschaft_bps_drop_rows");
    private static final MySQLContainer<?> MISSING_TABLE = container("mannschaft_bps_drop_missing");

    @SuppressWarnings("resource")
    private static MySQLContainer<?> container(String database) {
        return new MySQLContainer<>("mysql:8.0")
                .withDatabaseName(database)
                .withUsername("test")
                .withPassword("test")
                .withTmpFs(Map.of("/var/lib/mysql", "rw"))
                .withCommand("--log_bin_trust_function_creators=1");
    }

    public static boolean isDockerAvailable() {
        try {
            return "true".equalsIgnoreCase(System.getenv("CI")) || DockerClientFactory.instance().isDockerAvailable();
        } catch (Exception e) {
            return "true".equalsIgnoreCase(System.getenv("CI"));
        }
    }

    @BeforeAll
    void start() {
        FRESH.start();
        WITH_ROWS.start();
        MISSING_TABLE.start();
    }

    @AfterAll
    void stop() {
        FRESH.stop();
        WITH_ROWS.stop();
        MISSING_TABLE.stop();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-60b: 全 migration の後に表・索引・制約が残らない
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-60b: 全 migration の後、blog_post_shares も fk_bps_post・uq_bps_post_team・uq_bps_post_org・idx_bps_team・"
            + "idx_bps_org・idx_bps_shared_by・chk_blog_share_scope も無い。__drop_blog_post_shares.sql はちょうど 1 本で適用済み、"
            + "版は \\d+\\.\\d{14}、再 migrate は 0 件。共有が 0 行でも DROP は通る（AC-60c）")
    void ac60b_全migrationの後に表も制約も無い() throws Exception {
        MigrationInfo drop = dropMigration(FRESH);
        MigrationVersion before = versionBefore(FRESH, drop.getVersion());

        migrate(FRESH, before);
        List<String> othersBefore;
        try (Connection c = connection(FRESH)) {
            assertThat(tableExists(c, TABLE)).as("DROP の直前まで流した時点では表がある").isTrue();
            assertThat(count(c, "SELECT COUNT(*) FROM " + TABLE)).as("共有は 0 行").isZero();
            List<String> all = shareObjects(c);
            assertThat(all).as("DROP の直前には共有の表の 7 つがある")
                    .containsAll(SHARE_OBJECTS.stream().map(n -> TABLE + "." + n).toList());
            othersBefore = all.stream().filter(o -> !o.startsWith(TABLE + ".")).toList();
        }

        MigrateResult rest = flyway(FRESH).load().migrate();
        assertThat(rest.success).as("残りの migration（DROP を含む）").isTrue();

        try (Connection c = connection(FRESH)) {
            assertThat(tableExists(c, TABLE)).as(TABLE + " が無い").isFalse();
            assertThat(shareObjects(c)).as("共有の表の外部キー・索引・CHECK が残っていない（同名の索引を持つ別の表は変わらない）")
                    .containsExactlyInAnyOrderElementsOf(othersBefore);
        }

        Flyway again = flyway(FRESH).load();
        List<MigrationInfo> scripts = Arrays.stream(again.info().all())
                .filter(i -> i.getScript().endsWith(SCRIPT_SUFFIX))
                .toList();
        assertThat(scripts).as(SCRIPT_SUFFIX + " の migration").hasSize(1);
        assertThat(scripts.get(0).getState().isApplied()).as("適用済み").isTrue();
        assertThat(scripts.get(0).getVersion().getVersion()).as("V{major}.{yyyyMMddHHmmss}").matches("\\d+\\.\\d{14}");
        assertThat(again.migrate().migrationsExecuted).as("再 migrate の実行件数").isZero();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-60c: 既存の行があっても通り、親を巻き込まない
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-60c: DROP の直前まで流し、山田さんの個人記事 2 件と、それをサッカー部・協会へ共有した 3 行を入れてから流すと、"
            + "migrate は成功して blog_post_shares が無くなり、blog_posts の行数と status・updated_at・deleted_at・version は変わらない")
    void ac60c_既存の共有の行があっても通り親を巻き込まない() throws Exception {
        MigrationInfo drop = dropMigration(WITH_ROWS);
        migrate(WITH_ROWS, versionBefore(WITH_ROWS, drop.getVersion()));

        List<String> postsBefore;
        try (Connection c = connection(WITH_ROWS); Statement s = c.createStatement()) {
            long yamada = insertUser(s, "bps-drop-rows@example.com");
            long draft = insertPersonalPost(s, yamada, "bps-drop-rows-1", "DRAFT", false);
            long deleted = insertPersonalPost(s, yamada, "bps-drop-rows-2", "PUBLISHED", true);
            long soccer = 101L;
            long association = 202L;
            s.executeUpdate("INSERT INTO " + TABLE + " (blog_post_id, team_id, organization_id, shared_by) VALUES "
                    + "(" + draft + ", " + soccer + ", NULL, " + yamada + "), "
                    + "(" + draft + ", NULL, " + association + ", " + yamada + "), "
                    + "(" + deleted + ", " + soccer + ", NULL, " + yamada + ")");
            assertThat(count(c, "SELECT COUNT(*) FROM " + TABLE)).as("共有の行").isEqualTo(3);
            postsBefore = postsSnapshot(c);
            assertThat(postsBefore).hasSize(2);
        }

        MigrateResult rest = flyway(WITH_ROWS).load().migrate();
        assertThat(rest.success).as("共有の行があっても migrate は成功する").isTrue();

        try (Connection c = connection(WITH_ROWS)) {
            assertThat(tableExists(c, TABLE)).as(TABLE + " が無い").isFalse();
            assertThat(postsSnapshot(c)).as("blog_posts は 1 列も変わらない（CASCADE が親を巻き込まない）")
                    .isEqualTo(postsBefore);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-60c-2: 表が欠けているときは失敗する
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-60c-2: DROP の直前まで流して blog_post_shares だけを手で DROP してから流すと、migrate は失敗し、"
            + "flyway_schema_history で __drop_blog_post_shares.sql が成功扱いにならず、blog_posts は変わらない（IF EXISTS を付けた実装はここで落ちる）")
    void ac60c2_表が欠けていると失敗する() throws Exception {
        MigrationInfo drop = dropMigration(MISSING_TABLE);
        migrate(MISSING_TABLE, versionBefore(MISSING_TABLE, drop.getVersion()));

        List<String> postsBefore;
        try (Connection c = connection(MISSING_TABLE); Statement s = c.createStatement()) {
            long yamada = insertUser(s, "bps-drop-missing@example.com");
            insertPersonalPost(s, yamada, "bps-drop-missing-1", "DRAFT", false);
            insertPersonalPost(s, yamada, "bps-drop-missing-2", "PUBLISHED", true);
            postsBefore = postsSnapshot(c);
            s.execute("DROP TABLE " + TABLE);
            assertThat(tableExists(c, TABLE)).as("手で消した").isFalse();
        }

        assertThatThrownBy(() -> flyway(MISSING_TABLE).load().migrate())
                .as("表が欠けていれば migrate は失敗する（食い違いを黙って通さない）")
                .isInstanceOf(Exception.class);

        try (Connection c = connection(MISSING_TABLE)) {
            assertThat(count(c, "SELECT COUNT(*) FROM flyway_schema_history WHERE script LIKE '%" + SCRIPT_SUFFIX
                    + "' AND success = 1")).as(SCRIPT_SUFFIX + " が成功扱いになっていない").isZero();
            assertThat(postsSnapshot(c)).as("blog_posts は変わらない").isEqualTo(postsBefore);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 補助
    // ═════════════════════════════════════════════════════════════════════

    /** 説明名で DROP の migration を探す（ちょうど 1 本）。版は固定しない。 */
    private static MigrationInfo dropMigration(MySQLContainer<?> mysql) {
        List<MigrationInfo> scripts = Arrays.stream(flyway(mysql).load().info().all())
                .filter(i -> i.getScript().endsWith(SCRIPT_SUFFIX))
                .toList();
        assertThat(scripts).as(SCRIPT_SUFFIX + " で終わる migration（db/migration）").hasSize(1);
        return scripts.get(0);
    }

    /** DROP の版より前で最大の版（ここまで流してから行を入れる）。 */
    private static MigrationVersion versionBefore(MySQLContainer<?> mysql, MigrationVersion drop) {
        return Arrays.stream(flyway(mysql).load().info().all())
                .map(MigrationInfo::getVersion)
                .filter(v -> v != null && v.compareTo(drop) < 0)
                .max(Comparator.naturalOrder())
                .orElseThrow(() -> new AssertionError("DROP より前の版が無い"));
    }

    private static void migrate(MySQLContainer<?> mysql, MigrationVersion target) {
        MigrateResult result = flyway(mysql).outOfOrder(false).target(target).load().migrate();
        assertThat(result.success).as("DROP の直前（" + target + "）までの適用").isTrue();
    }

    /**
     * スキーマ全体で、共有の表の 7 つの名前を持つ制約・索引を「表.名前」で返す。
     *
     * <p>{@code idx_bps_team}・{@code idx_bps_org} は {@code blog_post_series} にも同名の索引がある（V6.001。MySQL の索引名は
     * 表ごと）。そのため「スキーマ全体で 0 件」ではなく、「DROP の後に残るのは、DROP の前から別の表にあったものだけ」で判定する。</p>
     */
    private static List<String> shareObjects(Connection c) throws SQLException {
        List<String> found = new ArrayList<>();
        String in = "('" + String.join("','", SHARE_OBJECTS) + "')";
        try (Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("SELECT TABLE_NAME, CONSTRAINT_NAME FROM information_schema.TABLE_CONSTRAINTS "
                    + "WHERE TABLE_SCHEMA = DATABASE() AND CONSTRAINT_NAME IN " + in)) {
                while (rs.next()) {
                    found.add(rs.getString(1) + "." + rs.getString(2));
                }
            }
            try (ResultSet rs = s.executeQuery("SELECT DISTINCT TABLE_NAME, INDEX_NAME FROM information_schema.STATISTICS "
                    + "WHERE TABLE_SCHEMA = DATABASE() AND INDEX_NAME IN " + in)) {
                while (rs.next()) {
                    String name = rs.getString(1) + "." + rs.getString(2);
                    if (!found.contains(name)) {
                        found.add(name);
                    }
                }
            }
        }
        return found;
    }

    /** 親の blog_posts の行数と、各行の status・updated_at・deleted_at・version。 */
    private static List<String> postsSnapshot(Connection c) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT id, status, updated_at, deleted_at, version FROM blog_posts ORDER BY id")) {
            while (rs.next()) {
                rows.add(rs.getLong(1) + "|" + rs.getString(2) + "|" + rs.getString(3) + "|" + rs.getString(4) + "|"
                        + rs.getLong(5));
            }
        }
        return rows;
    }

    private static long insertUser(Statement s, String email) throws SQLException {
        s.executeUpdate("INSERT INTO users (email, last_name, first_name, display_name, status, is_searchable, "
                + "handle_searchable, contact_approval_required, online_visibility, dm_receive_from, encryption_key_version, "
                + "locale, timezone, reporting_restricted, follow_list_visibility, care_notification_enabled, offline_only, "
                + "created_at, updated_at) VALUES ('" + email + "', '山田', '花子', '共有撤去試練', "
                + "'ACTIVE', 1, 1, 1, 'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())");
        try (ResultSet rs = s.executeQuery("SELECT id FROM users WHERE email = '" + email + "'")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /** 山田さんの個人記事（user_id だけ非 NULL）。updated_at・deleted_at は固定値。 */
    private static long insertPersonalPost(Statement s, long userId, String slug, String status, boolean deleted)
            throws SQLException {
        s.executeUpdate("INSERT INTO blog_posts (user_id, author_id, title, slug, body, status, published_at, version, "
                + "created_at, updated_at, deleted_at) VALUES (" + userId + ", " + userId + ", '共有撤去 " + slug + "', '"
                + slug + "', '本文', '" + status + "', " + ("PUBLISHED".equals(status) ? "'2026-01-01 00:00:00'" : "NULL")
                + ", 3, '2026-01-01 00:00:00', '" + FIXED_UPDATED_AT + "', "
                + (deleted ? "'" + FIXED_DELETED_AT + "'" : "NULL") + ")");
        try (ResultSet rs = s.executeQuery("SELECT id FROM blog_posts WHERE slug = '" + slug + "'")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static boolean tableExists(Connection c, String table) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM information_schema.TABLES "
                + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1) > 0;
            }
        }
    }

    private static long count(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static org.flywaydb.core.api.configuration.FluentConfiguration flyway(MySQLContainer<?> mysql) {
        return Flyway.configure()
                .dataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword())
                .locations("classpath:db/migration");
    }

    private static Connection connection(MySQLContainer<?> mysql) throws SQLException {
        return DriverManager.getConnection(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
    }
}
