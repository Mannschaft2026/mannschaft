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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ベースライン migration（{@code db/migration-baseline/B*__baseline.sql}）が、旧 V の全適用結果と同値であることを守る番人
 * （CMP-261201-2347）。
 *
 * <p>同じ MySQL コンテナに 2 つの DB を作る。</p>
 * <ul>
 *   <li>{@code eq_old}（旧 V 経由・履歴あり DB の経路）: まず {@code classpath:db/migration} だけで最新 B の版の
 *       1 つ手前の V まで適用し（旧 V で作った既存 DB の再現）、続けてアプリの既定（{@code application.yml} と同じ
 *       2 ロケーション、{@code outOfOrder=true}）で migrate する。履歴があるので B は適用されず、V の続きだけが
 *       流れることを番人化する。</li>
 *   <li>{@code eq_base}（B 経由・空 DB の経路）: アプリの既定で空 DB から migrate する。最新の B が旧 V を代替し、
 *       B の版より新しい V だけが追加で適用される。</li>
 * </ul>
 * <p>両者のスキーマ（表・列・索引・制約・ルーチン・トリガー・VIEW 定義）と、全表の全行（実行時刻依存の
 * {@code DEFAULT CURRENT_TIMESTAMP} / {@code ON UPDATE} 列を除く。行の並びに依らない SHA-256）が一致すれば、
 * B は「旧 V + それ以降の V」と同値である。</p>
 *
 * <p>B は積み増し方式（再生成しても旧 B は消さない。旧 B で作った DB の validate のため）。空 DB では Flyway が
 * 最新の B を選ぶので、本テストは最新の B を検査する。B と V の版の関係（版 ≤ 最新 B の新規 V の拒否など）は
 * Docker 不要の軽い番人 {@code FlywayBaselineVersionGuardTest} が守る。B の版以下の旧 V を後から編集すると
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
    private static final String[] APP_LOCATIONS = {"classpath:db/migration", "classpath:db/migration-baseline"};

    /** 16 進で比較する型（非 UTF-8 バイト列）。 */
    private static final Set<String> BINARY_TYPES =
            Set.of("binary", "varbinary", "blob", "tinyblob", "mediumblob", "longblob", "bit", "geometry");

    /** 実行時生成の値とみなす時刻幅（本テスト実行時刻の前後。接続・JVM の時差を吸収する）。 */
    private static final long RUNTIME_WINDOW_MILLIS = 14L * 60 * 60 * 1000;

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
    @DisplayName("B 経由の適用は旧 V 全適用と同じスキーマ・同じ全行・同じ VIEW 定義になり、履歴あり DB では B が適用されない")
    void ベースライン適用結果が旧V全適用と同値() throws Exception {
        long startedAt = System.currentTimeMillis();
        String baselineFile = latestBaselineFileName();
        MigrationVersion baselineVersion = MigrationVersion.fromVersion(matchOrFail(BASELINE_NAME, baselineFile));

        // V の一覧（Flyway の版順）。要素は {版, ファイル名}
        List<String[]> versioned = new ArrayList<>();
        try (Stream<Path> files = Files.list(MIGRATION_DIR)) {
            files.map(p -> p.getFileName().toString()).forEach(name -> {
                Matcher m = VERSIONED_NAME.matcher(name);
                if (m.matches()) {
                    versioned.add(new String[] {m.group(1), name});
                }
            });
        }
        versioned.sort(Comparator.comparing(a -> MigrationVersion.fromVersion(a[0])));
        // 最新 B の版の 1 つ手前の V（旧 V で途中まで作られた既存 DB の再現点）
        String historyTarget = null;
        for (String[] v : versioned) {
            if (MigrationVersion.fromVersion(v[0]).compareTo(baselineVersion) < 0) {
                historyTarget = v[0];
            }
        }
        assertThat(historyTarget).as("B の版より古い V が存在する").isNotNull();
        MigrationVersion historyTargetVersion = MigrationVersion.fromVersion(historyTarget);

        createDatabase("eq_old");
        createDatabase("eq_base");

        // 旧 V 経由（履歴あり DB の経路）: 旧 V だけで途中まで → アプリ既定のロケーションで続きを流す
        Flyway.configure().dataSource(url("eq_old"), "root", "test")
                .locations("classpath:db/migration").outOfOrder(true).target(historyTarget).load().migrate();
        Set<String> before = new HashSet<>(column("eq_old", "SELECT installed_rank FROM flyway_schema_history"));
        Flyway.configure().dataSource(url("eq_old"), "root", "test")
                .locations(APP_LOCATIONS).outOfOrder(true).load().migrate();
        assertThat(column("eq_old", "SELECT script FROM flyway_schema_history WHERE type = 'SQL_BASELINE'"))
                .as("履歴のある DB では B は適用されない").isEmpty();
        List<String> continued = new ArrayList<>();
        for (String row : column("eq_old",
                "SELECT installed_rank, script FROM flyway_schema_history WHERE version IS NOT NULL")) {
            String[] parts = row.split(" \\| ", 2);
            if (!before.contains(parts[0])) {
                continued.add(parts[1]);
            }
        }
        List<String> expectedContinuation = versioned.stream()
                .filter(v -> MigrationVersion.fromVersion(v[0]).compareTo(historyTargetVersion) > 0)
                .map(v -> v[1]).toList();
        assertThat(expectedContinuation).as("再現点より新しい V がある（番人が空振りしない）").isNotEmpty();
        assertThat(continued).as("履歴のある DB では V の続き（再現点より新しい V）だけが流れる")
                .containsExactlyInAnyOrderElementsOf(expectedContinuation);

        // B 経由（空 DB の経路）
        Flyway.configure().dataSource(url("eq_base"), "root", "test")
                .locations(APP_LOCATIONS).outOfOrder(true).load().migrate();

        // 履歴: 最新 B が 1 件（SQL_BASELINE）、B の版以下の V は適用されず、それより新しい V はすべて適用される
        List<String> expectedAfterBaseline = versioned.stream()
                .filter(v -> MigrationVersion.fromVersion(v[0]).compareTo(baselineVersion) > 0)
                .map(v -> v[1]).toList();
        List<String> baseHistory = column("eq_base",
                "SELECT script FROM flyway_schema_history WHERE type IN ('SQL','SQL_BASELINE') AND version IS NOT NULL");
        assertThat(column("eq_base", "SELECT script FROM flyway_schema_history WHERE type = 'SQL_BASELINE'"))
                .as("空 DB では最新の B が 1 件だけ適用される").containsExactly(baselineFile);
        assertThat(baseHistory).as("B + B より新しい V だけが適用される（旧 V は飛ばされる）")
                .containsExactlyInAnyOrderElementsOf(prepend(baselineFile, expectedAfterBaseline));

        // 同値性: スキーマ署名（VIEW 定義を含む）と全表の全行
        for (Map.Entry<String, String> q : signatureQueries().entrySet()) {
            TreeSet<String> old = new TreeSet<>(column("eq_old", q.getValue()));
            TreeSet<String> base = new TreeSet<>(column("eq_base", q.getValue()));
            assertThat(diff(old, base))
                    .as("[" + q.getKey() + "] 旧 V 全適用との差分（左のみ=旧にだけ存在 / 右のみ=B にだけ存在）")
                    .isEmpty();
        }
        Map<String, List<String[]>> columns = comparableColumns("eq_old");
        Set<String> runtimeColumns = runtimeGeneratedColumns("eq_old", columns,
                startedAt - RUNTIME_WINDOW_MILLIS, System.currentTimeMillis() + RUNTIME_WINDOW_MILLIS);
        System.out.println("[baseline-equivalence] 実行時生成として比較から外した列: " + new TreeSet<>(runtimeColumns));
        assertThat(diff(new TreeSet<>(rowDigests("eq_old", columns, runtimeColumns)),
                new TreeSet<>(rowDigests("eq_base", columns, runtimeColumns))))
                .as("全表の行数と全行ハッシュ（seed の欠落・過剰・値の違い。実行時生成の列 " + runtimeColumns.size()
                        + " 列を除く: " + new TreeSet<>(runtimeColumns) + "）").isEmpty();
    }

    // ---- 部品 ----

    /** 最新（版が最大）の B。B は積み増し方式で複数ありうる。空 DB では Flyway が最新の B を選ぶ。 */
    private static String latestBaselineFileName() throws IOException {
        try (Stream<Path> files = Files.list(BASELINE_DIR)) {
            List<String> names = files.map(p -> p.getFileName().toString())
                    .sorted(Comparator.comparing(n -> MigrationVersion.fromVersion(matchOrFail(BASELINE_NAME, n))))
                    .toList();
            assertThat(names).as("db/migration-baseline に B ファイルがある").isNotEmpty();
            return names.get(names.size() - 1);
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

    /**
     * 比較する列（表名 → 選択式の一覧）。{@code DEFAULT CURRENT_TIMESTAMP} / {@code ON UPDATE} を持つ列は実行時刻依存の
     * ため外す（{@code scripts/migration-baseline/dump_rows.py} と同じマスク）。バイナリ列は 16 進で選ぶ。
     */
    private static Map<String, List<String[]>> comparableColumns(String db) throws SQLException {
        // どの FK からも参照されない表の AUTO_INCREMENT 列は、旧 V の INSERT ... SELECT（ORDER BY なし）で採番順が
        // 実行ごとに変わりうる（例: template_modules）ため比較しない。中身は残りの列（自然キー）で比較される。
        // FK で参照される表の採番は参照側の列値として比較に残す。
        Set<String> referenced = new HashSet<>(column(db, "SELECT DISTINCT REFERENCED_TABLE_NAME "
                + "FROM information_schema.KEY_COLUMN_USAGE WHERE TABLE_SCHEMA = DATABASE() "
                + "AND REFERENCED_TABLE_NAME IS NOT NULL"));
        Map<String, List<String[]>> out = new HashMap<>();
        try (Connection c = DriverManager.getConnection(url(db), "root", "test");
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT TABLE_NAME, COLUMN_NAME, "
                     + "LOWER(CONCAT(COALESCE(COLUMN_DEFAULT, ''), ' ', EXTRA)), DATA_TYPE, "
                     + "LOWER(COLUMN_TYPE) "
                     + "FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = '" + db
                     + "' ORDER BY TABLE_NAME, ORDINAL_POSITION")) {
            while (rs.next()) {
                String defaultAndExtra = rs.getString(3);
                if (defaultAndExtra.contains("current_timestamp") || defaultAndExtra.contains("on update")) {
                    continue;
                }
                if (defaultAndExtra.contains("auto_increment") && !referenced.contains(rs.getString(1))) {
                    continue;
                }
                String col = "`" + rs.getString(2) + "`";
                String expr = BINARY_TYPES.contains(rs.getString(4)) ? "HEX(" + col + ")" : col;
                out.computeIfAbsent(rs.getString(1), k -> new ArrayList<>())
                        .add(new String[] {rs.getString(2), expr, rs.getString(5)});
            }
        }
        return out;
    }

    /**
     * 旧 V 経由の DB で「migration 実行時に生成された値」を持つ列（表名.列名）を求める。B の seed は生成時の値を
     * 写したもので、旧 V を今流すと {@code UTC_TIMESTAMP()} / {@code UUID()} 等の値は当然変わるため、その列は比較から外す。
     * 判定: 値が本テスト実行時刻の前後 14 時間以内の日時（時差込み）、または時刻部がその範囲に入る UUID（v1 / v7、
     * {@code UUID_TO_BIN(..., 1)} の並べ替え形も含む）。列のうち 1 値でも該当すれば列ごと外す（行数と他列は比較する）。
     */
    private static Set<String> runtimeGeneratedColumns(String db, Map<String, List<String[]>> columns,
                                                       long fromMillis, long toMillis) throws SQLException {
        Set<String> out = new HashSet<>();
        try (Connection c = DriverManager.getConnection(url(db), "root", "test"); Statement st = c.createStatement()) {
            for (Map.Entry<String, List<String[]>> e : columns.entrySet()) {
                if (e.getKey().equals(IGNORED_TABLE)) {
                    continue;
                }
                List<String[]> cols = e.getValue();
                StringBuilder sql = new StringBuilder("SELECT ");
                for (int i = 0; i < cols.size(); i++) {
                    sql.append(i > 0 ? ", " : "").append(cols.get(i)[1]);
                }
                try (ResultSet rs = st.executeQuery(sql.append(" FROM `").append(e.getKey()).append('`').toString())) {
                    while (rs.next()) {
                        for (int i = 0; i < cols.size(); i++) {
                            if (isRuntimeCandidateType(cols.get(i)[2])
                                    && isRuntimeValue(rs.getString(i + 1), fromMillis, toMillis)) {
                                out.add(e.getKey() + "." + cols.get(i)[0]);
                            }
                        }
                    }
                }
            }
        }
        return out;
    }

    /** 実行時生成値になりうる列型: datetime/timestamp 系列、および UUID を持つ char(36) / binary(16) / varchar(36) 系列。 */
    private static boolean isRuntimeCandidateType(String columnType) {
        String t = columnType.toLowerCase(java.util.Locale.ROOT);
        return t.startsWith("datetime") || t.startsWith("timestamp")
                || t.equals("char(36)") || t.equals("varchar(36)") || t.equals("binary(16)");
    }

    private static final Pattern DATETIME_VALUE = Pattern.compile("^\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}.*");
    private static final long UUID_V1_EPOCH_OFFSET = 0x01B21DD213814000L;

    private static boolean isRuntimeValue(String v, long from, long to) {
        if (v == null) {
            return false;
        }
        if (DATETIME_VALUE.matcher(v).matches()) {
            long ms = java.time.LocalDateTime.parse(v.substring(0, 19).replace(' ', 'T'))
                    .toInstant(java.time.ZoneOffset.UTC).toEpochMilli();
            return ms >= from && ms <= to;
        }
        String h = v.replace("-", "").toLowerCase(java.util.Locale.ROOT);
        if (h.length() != 32 || !h.matches("[0-9a-f]{32}")) {
            return false;
        }
        List<Long> candidates = new ArrayList<>();
        if (h.charAt(12) == '1') { // 標準並びの v1
            candidates.add(v1Millis(h.substring(13, 16), h.substring(8, 12), h.substring(0, 8)));
        }
        if (h.charAt(0) == '1') { // UUID_TO_BIN(uuid, 1) の並べ替え形の v1
            candidates.add(v1Millis(h.substring(1, 4), h.substring(4, 8), h.substring(8, 16)));
        }
        if (h.charAt(12) == '7') { // v7（先頭 48 ビットが Unix ミリ秒）
            candidates.add(Long.parseLong(h.substring(0, 12), 16));
        }
        return candidates.stream().anyMatch(ms -> ms >= from && ms <= to);
    }

    private static long v1Millis(String timeHi12bits, String timeMid, String timeLow) {
        long ts = (Long.parseLong(timeHi12bits, 16) << 48) | (Long.parseLong(timeMid, 16) << 32)
                | Long.parseLong(timeLow, 16);
        return (ts - UUID_V1_EPOCH_OFFSET) / 10_000L;
    }

    /**
     * 全表の「行数 + 全行の SHA-256」。各行は列値を連結した文字列にし、並べ替えてからハッシュする（行順・主キー有無に依らない）。
     * 比較対象の列は {@link #comparableColumns} から {@code skip}（実行時生成の列）を除いたもの。
     */
    private static List<String> rowDigests(String db, Map<String, List<String[]>> columns, Set<String> skip)
            throws Exception {
        List<String> tables = column(db, "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA = '" + db
                + "' AND TABLE_TYPE = 'BASE TABLE' AND TABLE_NAME <> '" + IGNORED_TABLE + "' ORDER BY TABLE_NAME");
        List<String> out = new ArrayList<>();
        try (Connection c = DriverManager.getConnection(url(db), "root", "test"); Statement st = c.createStatement()) {
            for (String t : tables) {
                List<String> cols = new ArrayList<>();
                for (String[] col : columns.getOrDefault(t, List.of())) {
                    if (!skip.contains(t + "." + col[0])) {
                        cols.add(col[1]);
                    }
                }
                if (cols.isEmpty()) {
                    cols.add("1");
                }
                List<String> rows = new ArrayList<>();
                try (ResultSet rs = st.executeQuery("SELECT " + String.join(", ", cols) + " FROM `" + t + "`")) {
                    int n = rs.getMetaData().getColumnCount();
                    while (rs.next()) {
                        StringBuilder sb = new StringBuilder();
                        for (int i = 1; i <= n; i++) {
                            String v = rs.getString(i);
                            // NULL と文字列を区別し、区切り文字を含む値で行が衝突しないよう長さを前置する
                            sb.append(v == null ? "N" : v.length() + ":" + v).append('\t');
                        }
                        rows.add(sb.toString());
                    }
                }
                Collections.sort(rows);
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                for (String r : rows) {
                    md.update(r.getBytes(StandardCharsets.UTF_8));
                    md.update((byte) '\n');
                }
                out.add(t + " = " + rows.size() + " 行 / sha256 " + HexFormat.of().formatHex(md.digest()));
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
                        + "FROM information_schema.ROUTINES WHERE ROUTINE_SCHEMA = DATABASE()",
                // VIEW_DEFINITION は `スキーマ名`.`表` で修飾されるため、DB 名を取り除いて比較する
                "VIEWS", "SELECT TABLE_NAME, REPLACE(VIEW_DEFINITION, CONCAT('`', DATABASE(), '`.'), ''), "
                        + "CHECK_OPTION, IS_UPDATABLE, SECURITY_TYPE, CHARACTER_SET_CLIENT, COLLATION_CONNECTION "
                        + "FROM information_schema.VIEWS WHERE TABLE_SCHEMA = DATABASE()");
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
