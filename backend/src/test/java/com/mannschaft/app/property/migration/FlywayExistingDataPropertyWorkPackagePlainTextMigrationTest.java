package com.mannschaft.app.property.migration;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.testcontainers.containers.MySQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261229-1251 AC-8: 旧実装が HTML エスケープして保存した題名・説明・経緯を平文へ戻す Flyway を、実 MySQL で固定する。
 *
 * <p>旧実装（jsoup）は {@code &} {@code <} {@code >} NBSP と、タブ・LF・CR 以外の U+0020 未満の文字と孤立サロゲートを
 * それぞれ {@code &amp;} {@code &lt;} {@code &gt;} {@code &nbsp;} {@code &#x..;} にしていた。
 * 垂直タブ・改ページ（{@code &#xb;} {@code &#xc;}）は LF にし、他の数値参照は除く。戻すのは 1 段だけで、利用者が書いた {@code &lt;} などの文字列（旧値 {@code &amp;lt;}）は残す。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("Flyway 既存データ: 物件履歴の題名・説明・経緯を平文へ戻す")
class FlywayExistingDataPropertyWorkPackagePlainTextMigrationTest {

    private static final String SCRIPT_SUFFIX = "__restore_plain_text_in_property_work_packages.sql";

    private static final List<String> TEXT_COLUMNS = List.of("title", "description", "incident_narrative");

    @SuppressWarnings("resource")
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("property_plain_text").withUsername("test").withPassword("test")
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
    @DisplayName("AC-8: 3 列とも実体参照を 1 段だけ戻し、NULL・空文字・該当なしの行と他の列（updated_at・version 含む）は変えない")
    void 実体参照を1段だけ平文へ戻す() throws Exception {
        // 旧値 → 期待値
        Map<String, String> cases = new LinkedHashMap<>();
        cases.put("C &amp; D &lt;E&gt;&nbsp;F&#xb;", "C & D <E>\u00a0F\n");
        cases.put("一&#xb;二&#xc;三", "一\n二\n三");
        cases.put("&amp;lt;", "&lt;");
        cases.put("&amp;amp;", "&amp;");
        cases.put("&amp;nbsp;", "&nbsp;");
        cases.put("&amp;#xb;", "&#xb;");
        cases.put("&quot;", "\"");
        cases.put("水&#x1;漏&#x1f;れ", "水漏れ");
        cases.put("絵&#xd83d;文&#xde00;字", "絵文字");
        cases.put("一行目\n二行目  C &amp; D", "一行目\n二行目  C & D");
        cases.put("外壁塗装 <b>x</b>\n二行目", "外壁塗装 <b>x</b>\n二行目");

        MigrationInfo[] target = previousAndRestore();
        flyway().target(target[0].getVersion()).load().migrate();

        Map<Long, List<String>> expected = new LinkedHashMap<>();
        Map<Long, Map<String, String>> before = new LinkedHashMap<>();
        try (Connection c = connection()) {
            try (Statement s = c.createStatement()) {
                s.execute("SET FOREIGN_KEY_CHECKS = 0");
            }
            long id = 1;
            for (Map.Entry<String, String> e : cases.entrySet()) {
                insert(c, id, e.getKey(), e.getKey(), e.getKey(), null);
                expected.put(id++, List.of(e.getValue(), e.getValue(), e.getValue()));
            }
            // 1 列だけに該当がある行
            insert(c, id, "A &amp; B", "説明", "経緯", null);
            expected.put(id++, List.of("A & B", "説明", "経緯"));
            insert(c, id, "題名", "A &amp; B", "経緯", null);
            expected.put(id++, List.of("題名", "A & B", "経緯"));
            insert(c, id, "題名", "説明", "A &amp; B", null);
            expected.put(id++, List.of("題名", "説明", "A & B"));
            // 論理削除済みの行も同じ旧値を持つ
            insert(c, id, "A &amp; B", "A &amp; B", "A &amp; B", "2026-02-03 04:05:06");
            expected.put(id++, List.of("A & B", "A & B", "A & B"));
            // NULL と空文字
            insert(c, id, "A &amp; B", null, null, null);
            expected.put(id++, java.util.Arrays.asList("A & B", null, null));
            insert(c, id, "", "", "", null);
            expected.put(id++, List.of("", "", ""));
            // TEXT の上限（65,535 バイト）いっぱいまで実体参照が並ぶ行
            String longest = "&amp;".repeat(13_107);
            insert(c, id, "題名", longest, "経緯", null);
            expected.put(id, List.of("題名", "&".repeat(13_107), "経緯"));
            for (Long key : expected.keySet()) {
                before.put(key, row(c, key));
            }
        }

        assertThat(flyway().target(target[1].getVersion()).load().migrate().migrationsExecuted).isEqualTo(1);

        try (Connection c = connection()) {
            for (Map.Entry<Long, List<String>> e : expected.entrySet()) {
                Map<String, String> was = before.get(e.getKey());
                Map<String, String> now = row(c, e.getKey());
                for (int i = 0; i < TEXT_COLUMNS.size(); i++) {
                    String column = TEXT_COLUMNS.get(i);
                    assertThat(now.remove(column)).as("%s 旧値「%s」", column, was.remove(column))
                            .isEqualTo(e.getValue().get(i));
                }
                assertThat(now).as("行 %d の他の列は不変（updated_at・version を含む）", e.getKey()).isEqualTo(was);
            }
        }
    }

    /** 復元 migration の直前の版と、復元 migration。 */
    private static MigrationInfo[] previousAndRestore() {
        MigrationInfo previous = null;
        for (MigrationInfo info : flyway().load().info().all()) {
            if (info.getScript().endsWith(SCRIPT_SUFFIX)) {
                assertThat(info.getVersion()).as("版は 316 系")
                        .isGreaterThan(MigrationVersion.fromVersion("316"))
                        .isLessThan(MigrationVersion.fromVersion("317"));
                assertThat(previous).as("復元 migration より前の版がある").isNotNull();
                return new MigrationInfo[]{previous, info};
            }
            previous = info;
        }
        throw new AssertionError("復元 migration（*" + SCRIPT_SUFFIX + "）が見つからない（未実装）");
    }

    private static void insert(Connection c, long id, String title, String description, String narrative,
                               String deletedAt) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO property_work_packages (id, scope_type, scope_id, "
                + "work_type, title, description, incident_narrative, created_by, version, created_at, updated_at, "
                + "deleted_at) VALUES (?, 'TEAM', 1, 'RENOVATION', ?, ?, ?, 1, 7, '2020-01-02 03:04:05', "
                + "'2020-01-02 03:04:05', ?)")) {
            ps.setLong(1, id);
            ps.setString(2, title);
            ps.setString(3, description);
            ps.setString(4, narrative);
            ps.setString(5, deletedAt);
            ps.executeUpdate();
        }
    }

    private static Map<String, String> row(Connection c, long id) throws SQLException {
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT * FROM property_work_packages WHERE id = " + id)) {
            assertThat(rs.next()).isTrue();
            Map<String, String> row = new LinkedHashMap<>();
            for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                row.put(rs.getMetaData().getColumnName(i), rs.getString(i));
            }
            return row;
        }
    }

    private static FluentConfiguration flyway() {
        return Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration");
    }

    private static Connection connection() throws SQLException {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }
}
