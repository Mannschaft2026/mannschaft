package com.mannschaft.app.common.migration;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIf;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MySQLContainer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ベースライン migration（{@code db/migration-baseline/B*__baseline.sql}）が、旧 V の全適用結果と同値であることを守る番人
 * （CMP-261201-2347）。
 *
 * <p>同じ MySQL コンテナに 2 つの DB を作り、片方は {@code classpath:db/migration} だけ（旧 V 全適用）、
 * もう片方はアプリの既定（{@code application.yml} と同じ 2 ロケーション、{@code outOfOrder=true}）で適用する。
 * 後者は B が旧 V を代替し、B の版より新しい V だけが追加で適用される。両者のスキーマ
 * （列・索引・制約・ルーチン・トリガー）と全表の行数が一致すれば、B は「旧 V + それ以降の V」と同値である。</p>
 *
 * <p>B は基準時点の main で生成する生成物で、基準より新しい V が main に入っても B は壊れない
 * （B は自分の版以下だけを代替し、新しい V は B の後に通常適用される）。一方、B の版以下の旧 V を後から編集すると
 * 本テストが差分で落ちる（旧 V は凍結資産）。再生成手順は {@code backend/scripts/migration-baseline/README.md}。</p>
 *
 * <p>Docker 未起動環境ではスキップされる。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIf("com.mannschaft.app.common.migration.FlywayBaselineEquivalenceTest#isDockerAvailable")
@DisplayName("Flyway ベースライン(B)と旧 V 全適用の同値性")
class FlywayBaselineEquivalenceTest {

    private static final Path BASELINE_DIR = Path.of("src", "main", "resources", "db", "migration-baseline");
    private static final Path MIGRATION_DIR = Path.of("src", "main", "resources", "db", "migration");
    private static final Pattern BASELINE_NAME = Pattern.compile("^B([0-9.]+)__.*\\.sql$");
    private static final Pattern VERSIONED_NAME = Pattern.compile("^V([0-9.]+)__.*\\.sql$");

    /** 比較しない揮発・履歴表。 */
    private static final String IGNORED_TABLE = "flyway_schema_history";

    @SuppressWarnings("resource")
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withUsername("test")
            .withPassword("test")
            .withTmpFs(Map.of("/var/lib/mysql", "rw"))
            // 本番 RDS パラメータグループ・他の Flyway テストと同条件（SchemaCollationPolicy）
            .withCommand("--log_bin_trust_function_creators=1", "--character-set-server=utf8mb4",
                    "--collation-server=utf8mb4_0900_ai_ci", "--default-time-zone=+00:00");

    public static boolean isDockerAvailable() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        } catch (Exception e) {
            return false;
        }
    }

    @BeforeAll
    void startContainer() {
        MYSQL.start();
    }

    @AfterAll
    void stopContainer() {
        MYSQL.stop();
    }

    @Test
    @DisplayName("B 経由の適用は旧 V 全適用と同じスキーマ・同じ行数になり、旧 V は履歴に現れない")
    void ベースライン適用結果が旧V全適用と同値() throws Exception {
        String baselineFile = singleBaselineFileName();
        MigrationVersion baselineVersion = MigrationVersion.fromVersion(
                matchOrFail(BASELINE_NAME, baselineFile));

        createDatabase("eq_old");
        createDatabase("eq_base");
        Flyway.configure().dataSource(url("eq_old"), "root", "test")
                .locations("classpath:db/migration").outOfOrder(true).load().migrate();
        Flyway.configure().dataSource(url("eq_base"), "root", "test")
                .locations("classpath:db/migration", "classpath:db/migration-baseline").outOfOrder(true).load().migrate();

        // 履歴: B が 1 件（SQL_BASELINE）、B の版以下の V は適用されず、それより新しい V はすべて適用される
        List<String> expectedAfterBaseline = new ArrayList<>();
        try (Stream<Path> files = Files.list(MIGRATION_DIR)) {
            files.map(p -> p.getFileName().toString()).forEach(name -> {
                Matcher m = VERSIONED_NAME.matcher(name);
                if (m.matches() && MigrationVersion.fromVersion(m.group(1)).compareTo(baselineVersion) > 0) {
                    expectedAfterBaseline.add(name);
                }
            });
        }
        List<String> baseHistory = column("eq_base",
                "SELECT script FROM flyway_schema_history WHERE type IN ('SQL','SQL_BASELINE') AND version IS NOT NULL");
        assertThat(column("eq_base", "SELECT script FROM flyway_schema_history WHERE type = 'SQL_BASELINE'"))
                .as("B は空 DB で 1 件だけ適用される").containsExactly(baselineFile);
        assertThat(baseHistory).as("B + B より新しい V だけが適用される（旧 V は飛ばされる）")
                .containsExactlyInAnyOrderElementsOf(prepend(baselineFile, expectedAfterBaseline));

        // 同値性: スキーマ署名と全表行数
        for (Map.Entry<String, String> q : signatureQueries().entrySet()) {
            TreeSet<String> old = new TreeSet<>(column("eq_old", q.getValue()));
            TreeSet<String> base = new TreeSet<>(column("eq_base", q.getValue()));
            assertThat(diff(old, base))
                    .as("[" + q.getKey() + "] 旧 V 全適用との差分（左のみ=旧にだけ存在 / 右のみ=B にだけ存在）")
                    .isEmpty();
        }
        assertThat(diff(new TreeSet<>(rowCounts("eq_old")), new TreeSet<>(rowCounts("eq_base"))))
                .as("全表の行数（seed の欠落・過剰）").isEmpty();
    }

    // ---- 部品 ----

    private static String singleBaselineFileName() throws IOException {
        try (Stream<Path> files = Files.list(BASELINE_DIR)) {
            List<String> names = files.map(p -> p.getFileName().toString()).sorted(Comparator.naturalOrder()).toList();
            assertThat(names).as("db/migration-baseline には B ファイルがちょうど 1 本").hasSize(1);
            return names.get(0);
        }
    }

    private static String matchOrFail(Pattern p, String s) {
        Matcher m = p.matcher(s);
        assertThat(m.matches()).as(s + " は " + p).isTrue();
        return m.group(1);
    }

    private static List<String> prepend(String head, List<String> rest) {
        List<String> all = new ArrayList<>();
        all.add(head);
        all.addAll(rest);
        return all;
    }

    private static String url(String db) {
        return MYSQL.getJdbcUrl().replaceAll("/test(\\?|$)", "/" + db + "$1");
    }

    private static void createDatabase(String db) throws SQLException {
        try (Connection c = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", "test");
             Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + db + " CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        }
    }

    private static List<String> column(String db, String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Connection c = DriverManager.getConnection(url(db), "root", "test");
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                StringBuilder sb = new StringBuilder();
                for (int i = 1; i <= n; i++) {
                    if (i > 1) {
                        sb.append(" | ");
                    }
                    sb.append(rs.getString(i));
                }
                out.add(sb.toString());
            }
        }
        return out;
    }

    private static List<String> rowCounts(String db) throws SQLException {
        List<String> tables = column(db, "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA = '" + db
                + "' AND TABLE_TYPE = 'BASE TABLE' AND TABLE_NAME <> '" + IGNORED_TABLE + "' ORDER BY TABLE_NAME");
        List<String> out = new ArrayList<>();
        try (Connection c = DriverManager.getConnection(url(db), "root", "test"); Statement st = c.createStatement()) {
            for (String t : tables) {
                try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM `" + t + "`")) {
                    rs.next();
                    out.add(t + " = " + rs.getLong(1));
                }
            }
        }
        return out;
    }

    /** スキーマ名を含めない署名クエリ（DB 名の違いで差が出ないよう、TABLE_SCHEMA = DATABASE() で絞る）。 */
    private static Map<String, String> signatureQueries() {
        String not = " AND TABLE_NAME <> '" + IGNORED_TABLE + "'";
        return Map.of(
                "TABLES", "SELECT TABLE_NAME, TABLE_TYPE, ENGINE, ROW_FORMAT, TABLE_COLLATION, TABLE_COMMENT "
                        + "FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE()" + not,
                "COLUMNS", "SELECT TABLE_NAME, COLUMN_NAME, ORDINAL_POSITION, COLUMN_TYPE, IS_NULLABLE, "
                        + "COLUMN_DEFAULT, EXTRA, CHARACTER_SET_NAME, COLLATION_NAME, COLUMN_KEY, COLUMN_COMMENT, "
                        + "GENERATION_EXPRESSION FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE()" + not,
                "STATISTICS", "SELECT TABLE_NAME, INDEX_NAME, SEQ_IN_INDEX, COLUMN_NAME, NON_UNIQUE, INDEX_TYPE, "
                        + "COLLATION, SUB_PART, IS_VISIBLE, EXPRESSION FROM information_schema.STATISTICS "
                        + "WHERE TABLE_SCHEMA = DATABASE()" + not,
                "KEY_COLUMN_USAGE", "SELECT TABLE_NAME, CONSTRAINT_NAME, ORDINAL_POSITION, COLUMN_NAME, "
                        + "REFERENCED_TABLE_NAME, REFERENCED_COLUMN_NAME FROM information_schema.KEY_COLUMN_USAGE "
                        + "WHERE TABLE_SCHEMA = DATABASE()" + not,
                "REFERENTIAL_CONSTRAINTS", "SELECT TABLE_NAME, CONSTRAINT_NAME, UPDATE_RULE, DELETE_RULE "
                        + "FROM information_schema.REFERENTIAL_CONSTRAINTS WHERE CONSTRAINT_SCHEMA = DATABASE()" + not,
                "CHECK_CONSTRAINTS", "SELECT CONSTRAINT_NAME, CHECK_CLAUSE FROM information_schema.CHECK_CONSTRAINTS "
                        + "WHERE CONSTRAINT_SCHEMA = DATABASE()",
                "TRIGGERS", "SELECT TRIGGER_NAME, EVENT_MANIPULATION, EVENT_OBJECT_TABLE, ACTION_TIMING, "
                        + "ACTION_STATEMENT FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA = DATABASE()",
                "ROUTINES", "SELECT ROUTINE_NAME, ROUTINE_TYPE, DTD_IDENTIFIER, ROUTINE_DEFINITION, IS_DETERMINISTIC "
                        + "FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA = DATABASE()");
    }

    private static List<String> diff(TreeSet<String> left, TreeSet<String> right) {
        List<String> out = new ArrayList<>();
        for (String s : left) {
            if (!right.contains(s)) {
                out.add("旧のみ: " + s);
            }
        }
        for (String s : right) {
            if (!left.contains(s)) {
                out.add("B のみ: " + s);
            }
        }
        return out.size() > 20 ? out.subList(0, 20) : out;
    }
}
