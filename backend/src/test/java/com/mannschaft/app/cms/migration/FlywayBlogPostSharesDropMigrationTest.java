package com.mannschaft.app.cms.migration;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.callback.Callback;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CMP-261216-1649 AC-60b・60c・60c-2: 共有の表 {@code blog_post_shares} の DROP を<b>実 Flyway migration</b>で検証する（試練）。
 *
 * <p>IT のスキーマは test プロファイルの {@code ddl-auto=create}（Entity 由来）なので、Entity を消せば IT の DB から表は
 * 消えるが、それでは「Flyway 適用後のスキーマ」を確かめたことにならない。版番号は並行 PR で採り直すことがあるので、
 * 対象は説明名 {@code __drop_blog_post_shares.sql} で探し、ファイル名（版）を固定しない。</p>
 *
 * <h2>コンテナを持たない（{@code FlywayFromScratchMigrationTest} へ相乗りする）</h2>
 * <p>実スキーマを要する検証は、MySQL コンテナを増やさず {@code FlywayFromScratchMigrationTest} に相乗りさせる決まり
 * （{@code backend/.claudecode.md} §18）。このクラスは本体の検証手順を持ち、Docker の要らない検査だけを自分で走らせる。</p>
 * <ul>
 *   <li>{@link Fixture}（Callback）: 相乗り先の旧 V 全適用（from-scratch）の途中、DROP の直前と直後で発火する。
 *       直前に表・7 つの制約と索引があり共有が 0 行であることを確かめてから、山田さんの個人記事 2 件と共有 3 行を入れる。
 *       直後に表と 7 つが消え、{@code blog_posts} が 1 列も変わらないことを確かめて、入れた行を片付ける（AC-60c）。
 *       全適用の後の検査（表・制約・索引が無い、migration がちょうど 1 本、再 migrate は 0 件）は
 *       {@link Fixture#assertDroppedAfterFullMigration} が行う（AC-60b）。</li>
 *   <li>{@link #verifyZeroRowsInFreshSchema}・{@link #verifyMissingTableFailsInFreshSchema}: 同じコンテナの別 schema に、
 *       ベースライン（B）経由で DROP の直前の版まで流してから検証する。共有が 0 行でも通ること（AC-60c）と、表を手で消してから
 *       流すと失敗し成功扱いにならないこと（AC-60c-2。{@code IF EXISTS} を付けた実装はここで落ちる）。
 *       B は旧 V の全適用と同値であることを {@code FlywayBaselineEquivalenceTest} が守るので、DROP の直前の状態は旧 V の
 *       全適用と同じになる。旧 V を先頭から流し直すより速い（README の実測で約 146 秒 → 約 23 秒）。</li>
 * </ul>
 */
@DisplayName("CMP-261216-1649 AC-60b・60c・60c-2 blog_post_shares の DROP の migration（試練。DB の検証は FlywayFromScratchMigrationTest に相乗り）")
public class FlywayBlogPostSharesDropMigrationTest {

    private static final String TABLE = "blog_post_shares";
    private static final String SCRIPT_SUFFIX = "__drop_blog_post_shares.sql";
    private static final Path MIGRATION_DIR = Path.of("src", "main", "resources", "db", "migration");
    /** アプリと同じロケーション。空 DB では最新の B が基準版以下の V を代替する。 */
    private static final String[] APP_LOCATIONS = {"classpath:db/migration", "classpath:db/migration-baseline"};
    /** DROP で一緒に消える外部キー・一意キー・索引・CHECK（B276 の baseline 2309〜2324 行の定義）。 */
    private static final List<String> SHARE_OBJECTS = List.of("fk_bps_post", "uq_bps_post_team", "uq_bps_post_org",
            "idx_bps_team", "idx_bps_org", "idx_bps_shared_by", "chk_blog_share_scope");
    /** ON UPDATE CURRENT_TIMESTAMP で動いたら分かるよう、過去の固定値を入れる。 */
    private static final String FIXED_UPDATED_AT = "2026-01-02 03:04:05";
    private static final String FIXED_DELETED_AT = "2026-02-03 04:05:06";
    private static final String FIXED_CREATED_AT = "2026-01-01 00:00:00";

    // ═════════════════════════════════════════════════════════════════════
    // Docker の要らない検査
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-60b: db/migration に __drop_blog_post_shares.sql で終わる migration はちょうど 1 本で、版は V{major}.{yyyyMMddHHmmss}")
    void ac60b_DROPのmigrationはちょうど1本で版の形を守る() throws IOException {
        List<String> names;
        try (Stream<Path> files = Files.list(MIGRATION_DIR)) {
            names = files.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(SCRIPT_SUFFIX)).toList();
        }
        assertThat(names).as(SCRIPT_SUFFIX + " で終わる migration").hasSize(1);
        assertThat(names.get(0)).as("V{major}.{yyyyMMddHHmmss}__...").matches("V\\d+\\.\\d{14}__drop_blog_post_shares\\.sql");
    }

    // ═════════════════════════════════════════════════════════════════════
    // 相乗り先の from-scratch の途中で発火する Callback（AC-60b・60c）
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 相乗り先の旧 V 全適用（from-scratch）の途中、DROP の直前と直後で発火する。初回の適用（fresh DB）でだけ証拠を持つ。
     */
    public static final class Fixture implements Callback {

        private List<String> objectsBeforeDrop;
        private List<String> postsBeforeDrop;
        private long postCountBeforeDrop;
        private List<Long> seededPostIds;
        private Long seededUserId;
        private Evidence evidence;

        /** DROP の直後に確かめた結果（直後の検査が通ったときだけ作る）。 */
        private record Evidence(String jdbcUrl, String catalog, List<String> objectsBeforeDrop, List<String> postsBefore,
                                List<String> postsAfter, long sharesSeeded) {
        }

        /** コンテナを起動し直すごとに証拠を捨てる。 */
        public void resetForContainer() {
            objectsBeforeDrop = null;
            postsBeforeDrop = null;
            seededPostIds = null;
            seededUserId = null;
            evidence = null;
        }

        @Override
        public boolean supports(Event event, Context context) {
            return (event == Event.BEFORE_EACH_MIGRATE || event == Event.AFTER_EACH_MIGRATE)
                    && context.getMigrationInfo() != null
                    && context.getMigrationInfo().getScript().endsWith(SCRIPT_SUFFIX);
        }

        @Override
        public boolean canHandleInTransaction(Event event, Context context) {
            return true;
        }

        @Override
        public String getCallbackName() {
            return "FlywayBlogPostSharesDropMigrationTest.Fixture";
        }

        @Override
        public void handle(Event event, Context context) {
            Connection c = context.getConnection();
            try {
                if (event == Event.BEFORE_EACH_MIGRATE) {
                    beforeDrop(c);
                } else {
                    afterDrop(c);
                }
            } catch (SQLException e) {
                throw new IllegalStateException("共有の表の DROP の検証（from-scratch の途中）に失敗", e);
            }
        }

        private void beforeDrop(Connection c) throws SQLException {
            resetForContainer();
            assertThat(tableExists(c, TABLE)).as("DROP の直前まで流した時点では表がある").isTrue();
            assertThat(count(c, "SELECT COUNT(*) FROM " + TABLE)).as("fresh DB なので共有は 0 行").isZero();
            List<String> all = shareObjects(c);
            assertThat(all).as("DROP の直前には共有の表の 7 つがある")
                    .containsAll(SHARE_OBJECTS.stream().map(n -> TABLE + "." + n).toList());
            objectsBeforeDrop = all;

            try (Statement s = c.createStatement()) {
                long yamada = insertUser(s, "bps-drop-rows@example.com");
                long draft = insertPersonalPost(s, yamada, "bps-drop-rows-1", "DRAFT", false);
                long deleted = insertPersonalPost(s, yamada, "bps-drop-rows-2", "PUBLISHED", true);
                seededUserId = yamada;
                seededPostIds = List.of(draft, deleted);
                long soccer = 101L;
                long association = 202L;
                s.executeUpdate("INSERT INTO " + TABLE + " (blog_post_id, team_id, organization_id, shared_by) VALUES "
                        + "(" + draft + ", " + soccer + ", NULL, " + yamada + "), "
                        + "(" + draft + ", NULL, " + association + ", " + yamada + "), "
                        + "(" + deleted + ", " + soccer + ", NULL, " + yamada + ")");
            }
            assertThat(count(c, "SELECT COUNT(*) FROM " + TABLE)).as("共有の行").isEqualTo(3);
            postsBeforeDrop = postsSnapshot(c, seededPostIds);
            assertThat(postsBeforeDrop).hasSize(2);
            postCountBeforeDrop = count(c, "SELECT COUNT(*) FROM blog_posts");
        }

        private void afterDrop(Connection c) throws SQLException {
            assertThat(objectsBeforeDrop).as("DROP の直前の Callback が先に発火している").isNotNull();
            assertThat(tableExists(c, TABLE)).as("共有の行が 3 行あっても DROP が通り、" + TABLE + " が無い").isFalse();
            List<String> othersBefore = objectsBeforeDrop.stream().filter(o -> !o.startsWith(TABLE + ".")).toList();
            assertThat(shareObjects(c)).as("共有の表の外部キー・索引・CHECK が残っていない（同名の索引を持つ別の表は変わらない）")
                    .containsExactlyInAnyOrderElementsOf(othersBefore);
            assertThat(count(c, "SELECT COUNT(*) FROM blog_posts")).as("blog_posts の行数は変わらない")
                    .isEqualTo(postCountBeforeDrop);
            List<String> postsAfter = postsSnapshot(c, seededPostIds);
            assertThat(postsAfter).as("blog_posts は 1 列も変わらない（CASCADE が親を巻き込まない）").isEqualTo(postsBeforeDrop);
            evidence = new Evidence(c.getMetaData().getURL(), c.getCatalog(), objectsBeforeDrop, postsBeforeDrop, postsAfter, 3);

            // 相乗り先の他の番人へ行を残さない。
            try (Statement s = c.createStatement()) {
                s.executeUpdate("DELETE FROM blog_posts WHERE id IN (" + seededPostIds.get(0) + ", " + seededPostIds.get(1) + ")");
                s.executeUpdate("DELETE FROM users WHERE id = " + seededUserId);
            }
        }

        /**
         * AC-60c: from-scratch の途中で、共有の行が 3 行ある状態から DROP が通り、親を巻き込まなかったこと。
         */
        public void assertDroppedWithRows(String jdbcUrl, String user, String password) throws SQLException {
            try (Connection c = DriverManager.getConnection(jdbcUrl, user, password)) {
                assertThat(evidence).as("このコンテナの初回 from-scratch で DROP の前後の Callback が通った証拠がある").isNotNull();
                assertThat(evidence.jdbcUrl()).isEqualTo(c.getMetaData().getURL());
                assertThat(evidence.catalog()).isEqualTo(c.getCatalog());
                assertThat(evidence.sharesSeeded()).as("DROP の直前に入れた共有の行").isEqualTo(3);
                assertThat(evidence.postsBefore()).hasSize(2);
                assertThat(evidence.postsAfter()).as("blog_posts の status・updated_at・deleted_at・version").isEqualTo(evidence.postsBefore());
            }
        }

        /**
         * AC-60b: 全 migration の後、表も 7 つの制約・索引も無い。{@code __drop_blog_post_shares.sql} はちょうど 1 本で適用済み、
         * 版は {@code \d+\.\d{14}}、再 migrate は 0 件。
         */
        public void assertDroppedAfterFullMigration(String jdbcUrl, String user, String password) throws SQLException {
            assertThat(evidence).as("このコンテナの初回 from-scratch で DROP の前後の Callback が通った証拠がある").isNotNull();
            try (Connection c = DriverManager.getConnection(jdbcUrl, user, password)) {
                assertThat(tableExists(c, TABLE)).as(TABLE + " が無い").isFalse();
                List<String> othersBefore = evidence.objectsBeforeDrop().stream()
                        .filter(o -> !o.startsWith(TABLE + ".")).toList();
                assertThat(shareObjects(c)).as("共有の表の外部キー・索引・CHECK が残っていない（同名の索引を持つ別の表は変わらない）")
                        .containsExactlyInAnyOrderElementsOf(othersBefore);
            }
            Flyway again = Flyway.configure().dataSource(jdbcUrl, user, password)
                    .locations("classpath:db/migration").outOfOrder(false).load();
            List<MigrationInfo> scripts = Arrays.stream(again.info().all())
                    .filter(i -> i.getScript().endsWith(SCRIPT_SUFFIX))
                    .toList();
            assertThat(scripts).as(SCRIPT_SUFFIX + " の migration").hasSize(1);
            assertThat(scripts.get(0).getState().isApplied()).as("適用済み").isTrue();
            assertThat(scripts.get(0).getVersion().getVersion()).as("V{major}.{yyyyMMddHHmmss}").matches("\\d+\\.\\d{14}");
            assertThat(again.migrate().migrationsExecuted).as("再 migrate の実行件数").isZero();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 相乗り先のコンテナの別 schema で行う検証（AC-60c の 0 行・AC-60c-2）
    // ═════════════════════════════════════════════════════════════════════

    /**
     * AC-60c（0 行）: 空の schema に B 経由で DROP の直前まで流し、共有が 0 行のまま残りを流すと成功して表が無くなる。
     *
     * @param schemaUrl 空の schema を指す JDBC URL（呼び出し側が作って片付ける）
     */
    public static void verifyZeroRowsInFreshSchema(String schemaUrl, String user, String password) throws SQLException {
        migrateToJustBeforeDrop(schemaUrl, user, password);
        try (Connection c = DriverManager.getConnection(schemaUrl, user, password)) {
            assertThat(tableExists(c, TABLE)).as("DROP の直前まで流した時点では表がある").isTrue();
            assertThat(count(c, "SELECT COUNT(*) FROM " + TABLE)).as("共有は 0 行").isZero();
        }

        MigrateResult rest = appFlyway(schemaUrl, user, password).load().migrate();
        assertThat(rest.success).as("共有が 0 行でも残りの migration（DROP を含む）は成功する").isTrue();

        try (Connection c = DriverManager.getConnection(schemaUrl, user, password)) {
            assertThat(tableExists(c, TABLE)).as(TABLE + " が無い").isFalse();
            assertThat(count(c, "SELECT COUNT(*) FROM flyway_schema_history WHERE script LIKE '%" + SCRIPT_SUFFIX
                    + "' AND success = 1")).as(SCRIPT_SUFFIX + " が成功で 1 行").isEqualTo(1);
        }
    }

    /**
     * AC-60c-2: 空の schema に B 経由で DROP の直前まで流し、{@code blog_post_shares} だけを手で DROP してから流すと、
     * migrate は失敗し、{@code flyway_schema_history} で {@code __drop_blog_post_shares.sql} が成功扱いにならず、
     * {@code blog_posts} は変わらない（{@code IF EXISTS} を付けた実装はここで落ちる）。
     *
     * @param schemaUrl 空の schema を指す JDBC URL（呼び出し側が作って片付ける）
     */
    public static void verifyMissingTableFailsInFreshSchema(String schemaUrl, String user, String password)
            throws SQLException {
        migrateToJustBeforeDrop(schemaUrl, user, password);

        List<String> postsBefore;
        try (Connection c = DriverManager.getConnection(schemaUrl, user, password); Statement s = c.createStatement()) {
            long yamada = insertUser(s, "bps-drop-missing@example.com");
            long draft = insertPersonalPost(s, yamada, "bps-drop-missing-1", "DRAFT", false);
            long deleted = insertPersonalPost(s, yamada, "bps-drop-missing-2", "PUBLISHED", true);
            postsBefore = postsSnapshot(c, List.of(draft, deleted));
            assertThat(postsBefore).hasSize(2);
            assertThat(count(c, "SELECT COUNT(*) FROM blog_posts")).as("blog_posts の行数").isEqualTo(2);
            s.execute("DROP TABLE " + TABLE);
            assertThat(tableExists(c, TABLE)).as("手で消した").isFalse();
        }

        assertThatThrownBy(() -> appFlyway(schemaUrl, user, password).load().migrate())
                .as("表が欠けていれば migrate は失敗する（食い違いを黙って通さない）")
                .isInstanceOf(Exception.class);

        try (Connection c = DriverManager.getConnection(schemaUrl, user, password)) {
            assertThat(count(c, "SELECT COUNT(*) FROM flyway_schema_history WHERE script LIKE '%" + SCRIPT_SUFFIX
                    + "' AND success = 1")).as(SCRIPT_SUFFIX + " が成功扱いになっていない").isZero();
            assertThat(count(c, "SELECT COUNT(*) FROM blog_posts")).as("blog_posts の行数は変わらない").isEqualTo(2);
            assertThat(postsSnapshot(c, null)).as("blog_posts は変わらない").isEqualTo(postsBefore);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 補助
    // ═════════════════════════════════════════════════════════════════════

    /** アプリと同じロケーション（B を含む）・本番の fresh 構築と同じ out-of-order 無効。 */
    private static FluentConfiguration appFlyway(String url, String user, String password) {
        return Flyway.configure().dataSource(url, user, password).locations(APP_LOCATIONS).outOfOrder(false);
    }

    /** 空の schema に、B 経由で DROP の版より前で最大の版まで流す。 */
    private static void migrateToJustBeforeDrop(String url, String user, String password) {
        MigrationInfo[] all = appFlyway(url, user, password).load().info().all();
        List<MigrationInfo> scripts = Arrays.stream(all).filter(i -> i.getScript().endsWith(SCRIPT_SUFFIX)).toList();
        assertThat(scripts).as(SCRIPT_SUFFIX + " で終わる migration（db/migration）").hasSize(1);
        MigrationVersion drop = scripts.get(0).getVersion();
        MigrationVersion before = Arrays.stream(all)
                .map(MigrationInfo::getVersion)
                .filter(v -> v != null && v.compareTo(drop) < 0)
                .max(Comparator.naturalOrder())
                .orElseThrow(() -> new AssertionError("DROP より前の版が無い"));
        MigrateResult result = appFlyway(url, user, password).target(before).load().migrate();
        assertThat(result.success).as("DROP の直前（" + before + "）までの適用").isTrue();
        try (Connection c = DriverManager.getConnection(url, user, password)) {
            assertThat(count(c, "SELECT COUNT(*) FROM flyway_schema_history WHERE script LIKE '%" + SCRIPT_SUFFIX + "'"))
                    .as("DROP はまだ流れていない").isZero();
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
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

    /**
     * 親の blog_posts の各行の id・status・updated_at・deleted_at・version。
     *
     * @param ids 対象の行（{@code null} なら全行。相乗り先の共有 DB では自分の入れた行だけを見る）
     */
    private static List<String> postsSnapshot(Connection c, List<Long> ids) throws SQLException {
        List<String> rows = new ArrayList<>();
        String where = ids == null ? "" : " WHERE id IN (" + String.join(", ", ids.stream().map(String::valueOf).toList()) + ")";
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT id, status, updated_at, deleted_at, version FROM blog_posts" + where
                     + " ORDER BY id")) {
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
                + "'ACTIVE', 1, 1, 1, 'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, '"
                + FIXED_CREATED_AT + "', '" + FIXED_CREATED_AT + "')");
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
                + slug + "', '本文', '" + status + "', " + ("PUBLISHED".equals(status) ? "'" + FIXED_CREATED_AT + "'" : "NULL")
                + ", 3, '" + FIXED_CREATED_AT + "', '" + FIXED_UPDATED_AT + "', "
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
}
