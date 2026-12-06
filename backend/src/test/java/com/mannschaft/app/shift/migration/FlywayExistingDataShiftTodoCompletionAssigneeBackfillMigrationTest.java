package com.mannschaft.app.shift.migration;

import com.mannschaft.app.todo.repository.TodoRepository;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.data.jpa.repository.Query;
import org.testcontainers.containers.MySQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CMP-261202-1548 検分 中2・中3 — 担当者行の無い既存シフト ToDo の補正を、15 分ごとの常駐バッチから一回きりの
 * Flyway（V279）へ移したことを実 MySQL で固定する（試練 AC-4 の移設先）。
 *
 * <p>期待する事後状態:</p>
 * <ol>
 *   <li>(a) 終了日（{@code slot_date}、{@code ends_next_day} なら翌日）が今日（JST）より前の、PERSONAL のシフト ToDo の
 *       うち OPEN / IN_PROGRESS・未削除のものを COMPLETED にする（{@code completed_at} あり・{@code completed_by} NULL）。
 *       時刻（{@code end_time}）は見ない。今日・昨日に終わる分（日跨ぎで今日終わる枠を含む）は常駐の完了バッチに任せる</li>
 *   <li>(b) そのあと、担当者行の無い PERSONAL のシフト ToDo（取消済み・論理削除済みを除く。是正前の Java 実装と同じ）に
 *       本人の担当者行（{@code user_id=scope_id}・{@code assigned_by=created_by}）を足す。既にある担当者行は変えない</li>
 *   <li>順序: 担当者行を足す時点で、終了済みの ToDo は既に COMPLETED（担当者行の INSERT 時点の状態をトリガで記録して確かめる）</li>
 *   <li>中2: (a) の UPDATE が失敗したら担当者行は 1 行も足さない（todos の UPDATE をトリガで失敗させる）。原因を除いて
 *       再適用すれば補正される</li>
 *   <li>「今日（JST）」は DB セッションのタイムゾーンに依存しない（コンテナの既定を UTC-10:00 にして確かめる）</li>
 *   <li>再実行しても何も実行されず結果が変わらない（冪等）</li>
 *   <li>完了候補のクエリ（{@code TodoRepository#findShiftSlotTodoCompletionCandidates}）が、同じ migration で足す
 *       {@code (status, linked_shift_slot_id)} の索引を使う（EXPLAIN）</li>
 * </ol>
 */
@EnabledIf("com.mannschaft.app.shift.migration.FlywayExistingDataShiftScheduleSetNullFkMigrationTest#isDockerAvailable")
class FlywayExistingDataShiftTodoCompletionAssigneeBackfillMigrationTest {

    /** 本補正の直前の migration（CMP-261202-1521 の V278）。 */
    private static final String BEFORE_BACKFILL = "278.20261203005220";
    private static final String COMPLETION_INDEX = "idx_todos_status_shift_slot";
    private static final long PUBLISHER = 930099L;
    private static final long OTHER_ASSIGNER = 930098L;

    /**
     * 既定のタイムゾーンを UTC-10:00 にする。CURDATE() や NOW() で「今日」を取ると、JST の日付と 1 日（多くの時間帯で）
     * ずれるので、セッションのタイムゾーンへの依存を検出できる。
     */
    @SuppressWarnings("resource")
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("shift_todo_backfill").withUsername("test").withPassword("test")
            .withTmpFs(Map.of("/var/lib/mysql", "rw"))
            .withCommand("--log_bin_trust_function_creators=1", "--default-time-zone=-10:00");

    @BeforeAll
    static void start() {
        MYSQL.start();
    }

    @AfterAll
    static void stop() {
        MYSQL.stop();
    }

    @Test
    void 終了済みを先に完了にし担当者行を補う_UPDATE失敗時は担当者行を足さない_冪等_索引を使う() throws Exception {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Tokyo"));
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion(BEFORE_BACKFILL)).load().migrate();

        Map<Long, List<String>> before = new LinkedHashMap<>();
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            insertFixtures(statement, today);
            for (long id = 940001; id <= 940012; id++) {
                before.put(id, snapshotUntouchedColumns(statement, id, null));
            }
            // 中2: todos の UPDATE を失敗させる
            statement.execute("CREATE TRIGGER trg_1548_fail_todo_update BEFORE UPDATE ON todos FOR EACH ROW "
                    + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'CMP-261202-1548 injected failure'");
        }

        Flyway latest = Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration").load();
        assertThatThrownBy(latest::migrate).as("完了の UPDATE が失敗したら migration は失敗する");
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            assertThat(count(statement, "SELECT COUNT(*) FROM todo_assignees"))
                    .as("中2: 完了の UPDATE が失敗したら担当者行は 1 行も足さない（既存の 1 行だけ）").isEqualTo(1);
            assertThat(status(statement, 940001)).as("完了も入らない（ロールバック）").isEqualTo("OPEN");
            statement.execute("DROP TRIGGER trg_1548_fail_todo_update");
            // 担当者行の INSERT 時点の ToDo の状態を記録する（完了が先であることの確認）
            statement.execute("CREATE TABLE zz_1548_assignee_order (todo_id BIGINT UNSIGNED, status_at_insert VARCHAR(20))");
            statement.execute("CREATE TRIGGER trg_1548_assignee_order BEFORE INSERT ON todo_assignees FOR EACH ROW "
                    + "INSERT INTO zz_1548_assignee_order SELECT NEW.todo_id, t.status FROM todos t WHERE t.id = NEW.todo_id");
        }

        latest.repair();
        assertThat(latest.migrate().success).isTrue();
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            assertAfterBackfill(statement, before);
            assertThat(orderLog(statement)).as("担当者行を足した時点で、終了済みの ToDo は既に COMPLETED（完了が先）")
                    .containsEntry(940001L, "COMPLETED").containsEntry(940002L, "COMPLETED")
                    .containsEntry(940004L, "COMPLETED")
                    .containsEntry(940003L, "OPEN").containsEntry(940005L, "OPEN");
            statement.execute("DROP TRIGGER trg_1548_assignee_order");
        }

        // 冪等: 再実行しても実行される migration は無く、結果も変わらない
        assertThat(latest.migrate().migrationsExecuted).isZero();
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            assertAfterBackfill(statement, before);
            assertCompletionCandidateQueryUsesIndex(statement, today);
        }
    }

    /**
     * 枠と ToDo を歴史スキーマ（V278 時点）へ投入する。終了日（JST の今日との比較）だけで分かれるよう日付を選ぶ。
     */
    private static void insertFixtures(Statement statement, LocalDate today) throws Exception {
        statement.executeUpdate("""
                INSERT INTO shift_schedules (id, team_id, title, period_type, start_date, end_date, status, created_by)
                VALUES (930001, 930001, '1548 補正', 'WEEKLY', '2026-01-01', '2026-01-07', 'PUBLISHED', %d)
                """.formatted(PUBLISHER));
        // 時刻は日付だけで決まることを示すため、end_time は終了日の判定と食い違う値も混ぜる
        statement.executeUpdate("""
                INSERT INTO shift_slots (id, schedule_id, slot_date, start_time, end_time, ends_next_day, assigned_user_ids)
                VALUES (930011, 930001, '%s', '09:00:00', '17:00:00', FALSE, '[930021]'),
                       (930012, 930001, '%s', '09:00:00', '23:59:00', FALSE, '[930021]'),
                       (930013, 930001, '%s', '22:00:00', '00:30:00', TRUE,  '[930021]'),
                       (930014, 930001, '%s', '22:00:00', '07:00:00', TRUE,  '[930021]'),
                       (930015, 930001, '%s', '00:00:00', '00:01:00', FALSE, '[930021]'),
                       (930016, 930001, '%s', '09:00:00', '17:00:00', FALSE, '[930021]')
                """.formatted(today.minusDays(2), today.minusDays(1), today.minusDays(1), today.minusDays(2), today,
                today.plusDays(3)));
        // T1 OPEN・終了日=今日-2 → 完了＋担当者行
        // T2 IN_PROGRESS・終了日=昨日 → 完了＋担当者行
        // T3 OPEN・昨日始まりの日跨ぎ（終了日=今日。00:30 に終わっていても日付だけでは確定しない）→ OPEN のまま＋担当者行
        // T4 OPEN・今日-2 始まりの日跨ぎ（終了日=昨日）→ 完了＋担当者行
        // T5 OPEN・今日（00:01 終了でも今日の分は常駐バッチに任せる）→ OPEN＋担当者行
        // T6 OPEN・未来 → OPEN＋担当者行
        // T7 CANCELLED → 変えない・担当者行を足さない
        // T8 OPEN・論理削除済み → 変えない・担当者行を足さない
        // T9 本人が完了済み → 完了日時・完了者を変えない・担当者行は足す
        // T10 OPEN・担当者行が既にある → 完了・担当者行は増やさず変えない
        // T11 シフト以外の個人 ToDo（期限切れ）→ 変えない・担当者行を足さない
        // T12 TEAM スコープの枠連動 ToDo → 変えない・担当者行を足さない
        statement.executeUpdate("""
                INSERT INTO todos
                  (id, scope_type, scope_id, title, status, priority, due_date, linked_shift_slot_id,
                   completed_at, completed_by, created_by, deleted_at)
                VALUES (940001, 'PERSONAL', 930021, 'T1', 'OPEN', 'MEDIUM', '%1$s', 930011, NULL, NULL, %3$d, NULL),
                       (940002, 'PERSONAL', 930022, 'T2', 'IN_PROGRESS', 'MEDIUM', '%2$s', 930012, NULL, NULL, %3$d, NULL),
                       (940003, 'PERSONAL', 930021, 'T3', 'OPEN', 'MEDIUM', '%2$s', 930013, NULL, NULL, %3$d, NULL),
                       (940004, 'PERSONAL', 930021, 'T4', 'OPEN', 'MEDIUM', '%1$s', 930014, NULL, NULL, %3$d, NULL),
                       (940005, 'PERSONAL', 930021, 'T5', 'OPEN', 'MEDIUM', NULL, 930015, NULL, NULL, %3$d, NULL),
                       (940006, 'PERSONAL', 930021, 'T6', 'OPEN', 'MEDIUM', NULL, 930016, NULL, NULL, %3$d, NULL),
                       (940007, 'PERSONAL', 930023, 'T7', 'CANCELLED', 'MEDIUM', NULL, 930011, NULL, NULL, %3$d, NULL),
                       (940008, 'PERSONAL', 930024, 'T8', 'OPEN', 'MEDIUM', NULL, 930011, NULL, NULL, %3$d,
                        '2026-01-02 03:04:05'),
                       (940009, 'PERSONAL', 930025, 'T9', 'COMPLETED', 'MEDIUM', NULL, 930011,
                        '2020-01-02 03:04:05', 930025, %3$d, NULL),
                       (940010, 'PERSONAL', 930026, 'T10', 'OPEN', 'MEDIUM', NULL, 930011, NULL, NULL, %3$d, NULL),
                       (940011, 'PERSONAL', 930021, 'T11', 'OPEN', 'MEDIUM', '%1$s', NULL, NULL, NULL, 930021, NULL),
                       (940012, 'TEAM', 930001, 'T12', 'OPEN', 'MEDIUM', NULL, 930011, NULL, NULL, %3$d, NULL)
                """.formatted(today.minusDays(2), today.minusDays(1), PUBLISHER));
        statement.executeUpdate("INSERT INTO todo_assignees (todo_id, user_id, assigned_by) VALUES (940010, 930026, "
                + OTHER_ASSIGNER + ")");
    }

    private static void assertAfterBackfill(Statement statement, Map<Long, List<String>> before) throws Exception {
        for (long id : List.of(940001L, 940002L, 940004L, 940010L)) {
            assertThat(status(statement, id)).as("T%d 終了日が今日より前 → COMPLETED", id - 940000).isEqualTo("COMPLETED");
            assertThat(string(statement, "SELECT completed_at FROM todos WHERE id = " + id))
                    .as("T%d completed_at が入る", id - 940000).isNotNull();
            assertThat(string(statement, "SELECT completed_by FROM todos WHERE id = " + id))
                    .as("T%d completed_by は NULL（システムによる完了）", id - 940000).isNull();
        }
        for (long id : List.of(940003L, 940005L, 940006L)) {
            assertThat(status(statement, id)).as("T%d 終了日が今日以降 → OPEN のまま（常駐バッチに任せる）", id - 940000)
                    .isEqualTo("OPEN");
            assertThat(string(statement, "SELECT completed_at FROM todos WHERE id = " + id)).isNull();
        }
        assertThat(status(statement, 940007)).isEqualTo("CANCELLED");
        assertThat(status(statement, 940008)).as("論理削除済みは変えない").isEqualTo("OPEN");
        assertThat(status(statement, 940009)).isEqualTo("COMPLETED");
        assertThat(string(statement, "SELECT completed_at FROM todos WHERE id = 940009"))
                .as("本人の完了日時を上書きしない").isEqualTo("2020-01-02 03:04:05");
        assertThat(string(statement, "SELECT completed_by FROM todos WHERE id = 940009")).isEqualTo("930025");
        assertThat(status(statement, 940011)).as("シフト以外は変えない").isEqualTo("OPEN");
        assertThat(status(statement, 940012)).as("TEAM スコープは変えない").isEqualTo("OPEN");

        for (long id : List.of(940001L, 940003L, 940004L, 940005L, 940006L)) {
            assertThat(assignees(statement, id)).as("T%d 本人の担当者行（assigned_by=作成者）", id - 940000)
                    .containsExactly("930021/" + PUBLISHER);
        }
        assertThat(assignees(statement, 940002)).containsExactly("930022/" + PUBLISHER);
        assertThat(assignees(statement, 940009)).as("本人が完了済みでも担当者行は補う").containsExactly("930025/" + PUBLISHER);
        assertThat(assignees(statement, 940010)).as("既にある担当者行は増やさず変えない")
                .containsExactly("930026/" + OTHER_ASSIGNER);
        assertThat(assignees(statement, 940007)).as("取消済みには足さない").isEmpty();
        assertThat(assignees(statement, 940008)).as("論理削除済みには足さない").isEmpty();
        assertThat(assignees(statement, 940011)).as("シフト以外には足さない").isEmpty();
        assertThat(assignees(statement, 940012)).as("TEAM スコープには足さない").isEmpty();
        assertThat(count(statement, "SELECT COUNT(*) FROM todo_assignees")).as("足すのは 7 行（T1〜T6・T9）＋既存 1 行").isEqualTo(8);

        for (long id = 940001; id <= 940012; id++) {
            // 比べるのは、バックフィル前（BEFORE_BACKFILL）の時点で在った列だけ。以後の migration が足した列
            // （例: V284 の cancel_reason）は、この migration の関心外なので突き合わせに入れない（CMP-261203-1211）。
            List<String> expected = before.get(id);
            List<String> columnsBefore = expected.stream().map(v -> v.substring(0, v.indexOf('='))).toList();
            assertThat(snapshotUntouchedColumns(statement, id, columnsBefore))
                    .as("T%d: status・completed_at・completed_by・updated_at 以外は不変", id - 940000)
                    .isEqualTo(expected);
        }
    }

    /**
     * 完了候補のクエリ（本番の native SQL をそのまま使う）が、足した索引を使うこと。シフト以外の未完了 ToDo と、
     * 過去の枠とその完了済みシフト ToDo を多く入れて統計を取り直し、索引が無ければ全件走査になる分布にする。
     */
    private static void assertCompletionCandidateQueryUsesIndex(Statement statement, LocalDate today) throws Exception {
        statement.execute("SET SESSION cte_max_recursion_depth = 100000");
        // 過去 1 年分の枠 10,000 件と、その完了済みシフト ToDo（1 枠 1 件）、シフト以外の未完了 ToDo 10,000 件
        statement.executeUpdate("""
                INSERT INTO shift_slots (id, schedule_id, slot_date, start_time, end_time, assigned_user_ids)
                WITH RECURSIVE seq (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < 10000)
                SELECT 1000000 + n, 930001, DATE_SUB('%s', INTERVAL MOD(n, 365) DAY), '09:00:00', '17:00:00', '[930030]'
                FROM seq
                """.formatted(today));
        statement.executeUpdate("""
                INSERT INTO todos (scope_type, scope_id, title, status, priority, linked_shift_slot_id,
                                   completed_at, created_by)
                WITH RECURSIVE seq (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < 10000)
                SELECT 'PERSONAL', 930030, CONCAT('bulk shift ', n), 'COMPLETED', 'MEDIUM', 1000000 + n,
                       '2026-01-01 00:00:00', 930021
                FROM seq
                """);
        statement.executeUpdate("""
                INSERT INTO todos (scope_type, scope_id, title, status, priority, created_by)
                WITH RECURSIVE seq (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < 10000)
                SELECT 'PERSONAL', 930030 + MOD(n, 50), CONCAT('bulk ', n), 'OPEN', 'MEDIUM', 930021
                FROM seq
                """);
        statement.execute("ANALYZE TABLE todos, shift_slots");
        String sql = TodoRepository.class.getMethod("findShiftSlotTodoCompletionCandidates",
                        long.class, LocalDate.class, int.class)
                .getAnnotation(Query.class).value()
                .replace(":afterId", "0").replace(":toDate", "'" + today + "'").replace(":limit", "500");
        List<String> plan = new ArrayList<>();
        String todosKey = null;
        try (ResultSet rs = statement.executeQuery("EXPLAIN " + sql)) {
            while (rs.next()) {
                String row = "table=" + rs.getString("table") + " type=" + rs.getString("type")
                        + " possible_keys=" + rs.getString("possible_keys") + " key=" + rs.getString("key")
                        + " rows=" + rs.getString("rows") + " Extra=" + rs.getString("Extra");
                plan.add(row);
                if ("t".equals(rs.getString("table"))) {
                    todosKey = rs.getString("key");
                }
            }
        }
        System.out.println("[CMP-261202-1548 EXPLAIN] " + String.join(" | ", plan));
        assertThat(todosKey).as("完了候補のクエリが %s を使う: %s", COMPLETION_INDEX, plan).isEqualTo(COMPLETION_INDEX);
    }

    private static Connection connect() throws Exception {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }

    private static String status(Statement statement, long todoId) throws Exception {
        return string(statement, "SELECT status FROM todos WHERE id = " + todoId);
    }

    private static String string(Statement statement, String sql) throws Exception {
        try (ResultSet rs = statement.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getString(1);
        }
    }

    private static int count(Statement statement, String sql) throws Exception {
        try (ResultSet rs = statement.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getInt(1);
        }
    }

    /** 担当者行の "user_id/assigned_by" の一覧（id 順）。 */
    private static List<String> assignees(Statement statement, long todoId) throws Exception {
        List<String> result = new ArrayList<>();
        try (ResultSet rs = statement.executeQuery(
                "SELECT user_id, assigned_by FROM todo_assignees WHERE todo_id = " + todoId + " ORDER BY id")) {
            while (rs.next()) {
                result.add(rs.getString(1) + "/" + rs.getString(2));
            }
        }
        return result;
    }

    private static Map<Long, String> orderLog(Statement statement) throws Exception {
        Map<Long, String> result = new LinkedHashMap<>();
        try (ResultSet rs = statement.executeQuery("SELECT todo_id, status_at_insert FROM zz_1548_assignee_order")) {
            while (rs.next()) {
                result.put(rs.getLong(1), rs.getString(2));
            }
        }
        return result;
    }

    /** status・completed_at・completed_by・updated_at 以外の全列（id は固定の数値のみ）。 */
    private static List<String> snapshotUntouchedColumns(Statement statement, long todoId, List<String> onlyColumns) throws Exception {
        List<String> values = new ArrayList<>();
        try (ResultSet rs = statement.executeQuery("SELECT * FROM todos WHERE id = " + todoId)) {
            assertThat(rs.next()).isTrue();
            for (int column = 1; column <= rs.getMetaData().getColumnCount(); column++) {
                String name = rs.getMetaData().getColumnName(column);
                if (!List.of("status", "completed_at", "completed_by", "updated_at").contains(name)
                        && (onlyColumns == null || onlyColumns.contains(name))) {
                    values.add(name + "=" + rs.getString(column));
                }
            }
        }
        return values;
    }
}
