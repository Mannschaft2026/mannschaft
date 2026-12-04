package com.mannschaft.app.shift.migration;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.testcontainers.containers.MySQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261202-1521 AC-9: 既存のシフト連携 ToDo の {@code linked_schedule_id} を補正する Flyway を、実 MySQL で固定する（試練 / red 先行）。
 *
 * <p>是正前の {@code ShiftToTaskService} は {@code linked_schedule_id} に {@code shift_schedules.id} を入れていた
 * （この列は予定 {@code schedules} との連携専用で、誤用）。補正は「シフト連携 ToDo（{@code linked_shift_slot_id} あり）のうち、
 * {@code linked_schedule_id} が<b>その枠の schedule_id と等しい</b>もの」だけを NULL にする（陣立て書: 枠の schedule_id で絞る）。
 * 予定連携の本物の {@code linked_schedule_id} を壊さないための絞り込みである。</p>
 *
 * <p>期待する事後状態（migration 本体は出陣で書く。最新の migration 適用前の状態を歴史スキーマへ SQL で投入して検証する）:</p>
 * <ul>
 *   <li>枠の schedule_id と一致するシフト連携 ToDo は、状態（OPEN / COMPLETED）・論理削除・枠の論理削除を問わず NULL になる</li>
 *   <li>一致しないもの（本物の予定連携を持つシフト枠連動 ToDo）と、シフト枠連動でない予定連携 ToDo は変えない</li>
 *   <li>{@code linked_schedule_id} と {@code updated_at} 以外の列は不変・行数不変・担当者行（todo_assignees）は作らない・status を変えない</li>
 *   <li>再実行しても何も実行されず結果が変わらない（冪等）</li>
 * </ul>
 * <p>解除（{@code TodoScheduleLinkService}）で既に消えた {@code schedules.linked_todo_id} は元に戻せない（開発環境のみ。台帳に記録）。</p>
 */
@EnabledIf("com.mannschaft.app.shift.migration.FlywayExistingDataShiftScheduleSetNullFkMigrationTest#isDockerAvailable")
class FlywayExistingDataShiftTodoLinkedScheduleRepairMigrationTest {

    /** 本 CMP の補正 migration が入る直前の最新 migration（V277）。これ以降が補正の対象。 */
    private static final String BEFORE_REPAIR = "277.20261202030245";

    /**
     * 本 CMP の補正 migration（V278）。適用をここで止める。後続の V279（CMP-261202-1548: 終了済みシフト ToDo の完了・
     * 担当者行の補正）は status と todo_assignees を変えるため、本テストの「status 不変・担当者行を作らない」の検証範囲外
     * （V279 の検証は FlywayExistingDataShiftTodoCompletionAssigneeBackfillMigrationTest）。
     */
    private static final String REPAIR = "278.20261203005220";

    @SuppressWarnings("resource")
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("shift_todo_repair").withUsername("test").withPassword("test")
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
    void 枠のscheduleIdと一致するシフト連携ToDoだけlinkedScheduleIdをNULLにし他は保持する() throws Exception {
        Map<Long, List<String>> before = new LinkedHashMap<>();
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion(BEFORE_REPAIR)).load().migrate();
        try (Connection connection = DriverManager.getConnection(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                    INSERT INTO shift_schedules
                      (id, team_id, title, period_type, start_date, end_date, status)
                    VALUES (910001, 910001, 'シフト1', 'WEEKLY', '2026-01-01', '2026-01-07', 'PUBLISHED'),
                           (910002, 910001, 'シフト2', 'WEEKLY', '2026-01-01', '2026-01-07', 'ARCHIVED'),
                           (910003, 910001, 'シフト3', 'WEEKLY', '2026-01-01', '2026-01-07', 'PUBLISHED'),
                           (910004, 910001, 'シフト4', 'WEEKLY', '2026-01-01', '2026-01-07', 'PUBLISHED'),
                           (910005, 910001, 'シフト5', 'WEEKLY', '2026-01-01', '2026-01-07', 'PUBLISHED')
                    """);
            // 枠 910011 は論理削除済み（補正は枠の生死を問わない）
            statement.executeUpdate("""
                    INSERT INTO shift_slots
                      (id, schedule_id, slot_date, start_time, end_time, assigned_user_ids, deleted_at)
                    VALUES (910011, 910001, '2026-01-02', '09:00:00', '17:00:00', '[910021]', NULL),
                           (910012, 910002, '2026-01-02', '09:00:00', '17:00:00', '[910021]', NULL),
                           (910013, 910003, '2026-01-02', '09:00:00', '17:00:00', '[910021]', NULL),
                           (910014, 910004, '2026-01-02', '09:00:00', '17:00:00', '[910021]', '2026-02-03 04:05:06'),
                           (910015, 910005, '2026-01-03', '09:00:00', '17:00:00', '[910022]', NULL)
                    """);
            // id=1..: 補正対象（枠の schedule_id と一致）
            //   T1: OPEN                    枠910011(schedule 910001) linked_schedule_id=910001
            //   T2: COMPLETED               枠910012(schedule 910002) linked_schedule_id=910002
            //   T3: OPEN・論理削除済み        枠910014(schedule 910004, 枠も論理削除) linked_schedule_id=910004
            // 補正対象外
            //   T4: シフト枠連動だが、本物の予定連携（枠の schedule_id と不一致）linked_schedule_id=555001
            //   T5: シフト枠連動でない予定連携 ToDo                              linked_schedule_id=910003（シフト表 910003 と偶然同じ番号）
            //   T6: どちらの連携もない通常の個人 ToDo
            //   T7: シフト枠連動で linked_schedule_id が枠の schedule_id と偶然一致するが、予定（schedules）側が
            //       linked_todo_id でこの ToDo を指している＝正当な予算連携（予定との 1:1 連携）。補正してはならない
            statement.executeUpdate("""
                    INSERT INTO todos
                      (id, scope_type, scope_id, title, status, priority, linked_schedule_id, linked_shift_slot_id,
                       created_by, deleted_at)
                    VALUES (920001, 'PERSONAL', 910021, 'T1 シフト勤務', 'OPEN', 'MEDIUM', 910001, 910011, 910099, NULL),
                           (920002, 'PERSONAL', 910021, 'T2 シフト勤務', 'COMPLETED', 'MEDIUM', 910002, 910012, 910099, NULL),
                           (920003, 'PERSONAL', 910021, 'T3 シフト勤務', 'OPEN', 'MEDIUM', 910004, 910014, 910099,
                            '2026-03-04 05:06:07'),
                           (920004, 'PERSONAL', 910021, 'T4 シフト枠連動＋予定連携', 'OPEN', 'MEDIUM', 555001, 910013, 910099, NULL),
                           (920005, 'PERSONAL', 910021, 'T5 予定連携', 'OPEN', 'MEDIUM', 910003, NULL, 910021, NULL),
                           (920006, 'PERSONAL', 910021, 'T6 通常', 'OPEN', 'MEDIUM', NULL, NULL, 910021, NULL),
                           (920007, 'PERSONAL', 910022, 'T7 正当な予定連携', 'OPEN', 'MEDIUM', 910005, 910015, 910099, NULL)
                    """);
            statement.executeUpdate("""
                    INSERT INTO schedules (id, team_id, title, start_at, linked_todo_id)
                    VALUES (910005, 910001, 'T7 の予定', '2026-01-03 09:00:00', 920007)
                    """);
            for (long id = 920001; id <= 920007; id++) {
                before.put(id, snapshotBusinessColumns(statement, id));
            }
            assertThat(count(statement, "SELECT COUNT(*) FROM todo_assignees")).as("前提: 担当者行は無い").isZero();
        }

        Flyway latest = Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration").target(MigrationVersion.fromVersion(REPAIR)).load();
        assertThat(latest.migrate().success).isTrue();

        try (Connection connection = DriverManager.getConnection(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
             Statement statement = connection.createStatement()) {
            assertAfterRepair(statement, before);
        }

        // 冪等: 再実行しても実行される migration は無く、結果も変わらない
        assertThat(latest.migrate().migrationsExecuted).isZero();
        try (Connection connection = DriverManager.getConnection(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
             Statement statement = connection.createStatement()) {
            assertAfterRepair(statement, before);
        }
    }

    private static void assertAfterRepair(Statement statement, Map<Long, List<String>> before) throws Exception {
        assertThat(linkedScheduleId(statement, 920001)).as("T1 一致 → NULL").isNull();
        assertThat(linkedScheduleId(statement, 920002)).as("T2 COMPLETED でも一致 → NULL").isNull();
        assertThat(linkedScheduleId(statement, 920003)).as("T3 論理削除済み・枠も論理削除でも一致 → NULL").isNull();
        assertThat(linkedScheduleId(statement, 920004)).as("T4 枠の schedule_id と不一致の本物の予定連携は触らない")
                .isEqualTo(555001L);
        assertThat(linkedScheduleId(statement, 920005)).as("T5 シフト枠連動でない予定連携は触らない")
                .isEqualTo(910003L);
        assertThat(linkedScheduleId(statement, 920006)).as("T6 通常の ToDo は NULL のまま").isNull();
        assertThat(linkedScheduleId(statement, 920007))
                .as("T7 予定側の linked_todo_id が指している正当な連携は、番号が枠の schedule_id と一致しても触らない")
                .isEqualTo(910005L);

        for (long id = 920001; id <= 920007; id++) {
            assertThat(snapshotBusinessColumns(statement, id))
                    .as("T%d: linked_schedule_id と updated_at 以外は不変（status・linked_shift_slot_id・deleted_at 含む）", id - 920000)
                    .isEqualTo(before.get(id));
        }
        assertThat(count(statement, "SELECT COUNT(*) FROM todos WHERE id BETWEEN 920001 AND 920007"))
                .as("行数は不変（削除しない）").isEqualTo(7);
        assertThat(count(statement, "SELECT COUNT(*) FROM todo_assignees"))
                .as("本補正は担当者行を作らない（1548 の補正の仕事）").isZero();
    }

    private static Long linkedScheduleId(Statement statement, long todoId) throws Exception {
        try (ResultSet rs = statement.executeQuery("SELECT linked_schedule_id FROM todos WHERE id = " + todoId)) {
            assertThat(rs.next()).isTrue();
            long value = rs.getLong(1);
            return rs.wasNull() ? null : value;
        }
    }

    private static int count(Statement statement, String sql) throws Exception {
        try (ResultSet rs = statement.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getInt(1);
        }
    }

    /** linked_schedule_id・updated_at 以外の全列を SQL 値のまま並べる（id は固定のテーブル名・数値のみ）。 */
    private static List<String> snapshotBusinessColumns(Statement statement, long todoId) throws Exception {
        List<String> values = new ArrayList<>();
        try (ResultSet rs = statement.executeQuery("SELECT * FROM todos WHERE id = " + todoId)) {
            assertThat(rs.next()).isTrue();
            for (int column = 1; column <= rs.getMetaData().getColumnCount(); column++) {
                String name = rs.getMetaData().getColumnName(column);
                if (!List.of("linked_schedule_id", "updated_at").contains(name)) {
                    values.add(name + "=" + rs.getString(column));
                }
            }
        }
        return values;
    }
}
