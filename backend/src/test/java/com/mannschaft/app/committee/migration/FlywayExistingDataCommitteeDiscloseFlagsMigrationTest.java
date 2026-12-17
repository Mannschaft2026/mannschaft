package com.mannschaft.app.committee.migration;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.testcontainers.containers.MySQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 委員会の開示フラグ追加（CMP-261126-1101）の移行で、既存委員会が「名前だけ」（4 フラグとも false）になることを、
 * 追加直前のスキーマにある既存行を実 Flyway で移行して確かめる。
 *
 * <p>移行前の上限は本試練作成時点の origin/main 最新 migration（V276.20261201041636）。対象 DDL の版番号は
 * 実装時に採番されるため固定せず、最新まで移行した結果の列定義と既存行の値を検査する。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class FlywayExistingDataCommitteeDiscloseFlagsMigrationTest {

    private static final List<String> FLAGS = List.of(
            "disclose_status", "disclose_period", "disclose_purpose_tag", "disclose_description");

    @Test
    void 既存委員会は移行後に4開示フラグがNOT_NULL既定falseで全てfalseになり他の列を保つ() throws Exception {
        try (var mysql = new MySQLContainer<>("mysql:8.0").withDatabaseName("committee_disclose_migration")
                .withUsername("test").withPassword("test").withTmpFs(java.util.Map.of("/var/lib/mysql", "rw"))
                .withCommand("--log_bin_trust_function_creators=1")) {
            mysql.start();
            var before = Flyway.configure().dataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword())
                    .locations("classpath:db/migration").outOfOrder(false)
                    .target(MigrationVersion.fromVersion("276.20261201041636")).load().migrate();
            assertThat(before.success).isTrue();
            List<List<Object>> existing;
            try (var connection = DriverManager.getConnection(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword())) {
                assertThat(flagColumns(connection)).isEmpty();
                try (var off = connection.createStatement()) {
                    off.execute("SET FOREIGN_KEY_CHECKS = 0");
                }
                try (var insert = connection.prepareStatement("INSERT INTO committees "
                        + "(id,organization_id,name,description,purpose_tag,start_date,end_date,status,visibility_to_org,"
                        + "created_by,created_at,updated_at,deleted_at) VALUES "
                        + "(?,9101,?,'移行前説明','GOVERNANCE','2026-04-01','2027-03-31',?,?,1,NOW(),NOW(),NULL)")) {
                    String[][] rows = {{"移行前NAME_ONLY", "ACTIVE", "NAME_ONLY"},
                            {"移行前NAME_AND_PURPOSE", "CLOSED", "NAME_AND_PURPOSE"},
                            {"移行前HIDDEN", "DRAFT", "HIDDEN"}};
                    for (int i = 0; i < rows.length; i++) {
                        insert.setLong(1, 911261101L + i);
                        insert.setString(2, rows[i][0]);
                        insert.setString(3, rows[i][1]);
                        insert.setString(4, rows[i][2]);
                        insert.executeUpdate();
                    }
                }
                existing = actualRows(connection);
                assertThat(existing).hasSize(3);
            }

            var after = Flyway.configure().dataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword())
                    .locations("classpath:db/migration").outOfOrder(false).load().migrate();
            assertThat(after.success).isTrue();
            assertThat(after.migrationsExecuted).as("開示フラグ追加の migration が存在する").isGreaterThanOrEqualTo(1);
            try (var connection = DriverManager.getConnection(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword())) {
                assertThat(actualRows(connection)).isEqualTo(existing);
                assertThat(flagColumns(connection)).containsExactlyInAnyOrder(
                        "disclose_status:NO:0", "disclose_period:NO:0",
                        "disclose_purpose_tag:NO:0", "disclose_description:NO:0");
                try (var query = connection.createStatement(); var rows = query.executeQuery("SELECT "
                        + String.join(",", FLAGS) + " FROM committees WHERE id BETWEEN 911261101 AND 911261103")) {
                    int count = 0;
                    while (rows.next()) {
                        for (int i = 1; i <= FLAGS.size(); i++) {
                            assertThat(rows.getBoolean(i)).as(FLAGS.get(i - 1)).isFalse();
                        }
                        count++;
                    }
                    assertThat(count).isEqualTo(3);
                }
            }
        }
    }

    private List<List<Object>> actualRows(Connection connection) throws Exception {
        var values = new ArrayList<List<Object>>();
        try (var query = connection.createStatement(); var rows = query.executeQuery("SELECT "
                + "id,name,description,purpose_tag,start_date,end_date,status,visibility_to_org,created_by "
                + "FROM committees WHERE id BETWEEN 911261101 AND 911261103 ORDER BY id")) {
            while (rows.next()) {
                var row = new ArrayList<Object>();
                for (int i = 1; i <= 9; i++) row.add(rows.getObject(i));
                values.add(row);
            }
        }
        return values;
    }

    private List<String> flagColumns(Connection connection) throws Exception {
        var values = new ArrayList<String>();
        try (var query = connection.createStatement(); var rows = query.executeQuery("SELECT "
                + "COLUMN_NAME,IS_NULLABLE,COLUMN_DEFAULT FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() "
                + "AND TABLE_NAME='committees' AND COLUMN_NAME IN ('disclose_status','disclose_period',"
                + "'disclose_purpose_tag','disclose_description')")) {
            while (rows.next()) values.add(rows.getString(1) + ":" + rows.getString(2) + ":" + rows.getString(3));
        }
        return values;
    }
}
