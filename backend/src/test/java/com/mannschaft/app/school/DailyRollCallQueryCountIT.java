package com.mannschaft.app.school;

import com.mannschaft.app.schedule.AttendanceStatus;
import com.mannschaft.app.school.entity.AbsenceReason;
import com.mannschaft.app.school.entity.AttendanceLocation;
import com.mannschaft.app.school.entity.DailyAttendanceRecordEntity;
import com.mannschaft.app.school.repository.DailyAttendanceRecordRepository;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** CMP-261002-0803。実 MySQL が受信した日次出欠の読み書きを、HTTP リクエストの業務 TX で計測する。 */
@Isolated
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class DailyRollCallQueryCountIT extends SchoolAttendanceAuthzFixture {
    @Autowired
    private TransactionTemplate tx;
    @Autowired
    private DailyAttendanceRecordRepository daily;

    @BeforeEach
    void setUp() {
        tx.executeWithoutResult(s -> seedWorld());
    }

    @AfterEach
    void tearDown() {
        tx.executeWithoutResult(s -> purgeWorld());
    }

    @ParameterizedTest
    @EnumSource(Scenario.class)
    @DisplayName("点呼の新規・更新・混在それぞれで人数を増やしても実 SQL の文数が変わらない")
    void statementCountDoesNotGrow(Scenario scenario) throws Exception {
        List<Long> students = tx.execute(s -> {
            List<Long> enrolled = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                Long student = newUser("sql-" + i);
                addMember(student, teamAId);
                enrolled.add(student);
            }
            return enrolled;
        });
        int smallSize = scenario == Scenario.MIXED ? 2 : 1;
        StatementCounts small = saveAndCount(date.plusDays(7), students.subList(0, smallSize), scenario);
        StatementCounts large = saveAndCount(date.plusDays(8), students, scenario);

        assertThat(large).as("%s: %s 人 %s、200 人 %s", scenario, smallSize, small, large).isEqualTo(small);
        assertThat(large.selects()).isEqualTo(scenario == Scenario.EXISTING ? 1L : 2L);
        assertThat(large.inserts()).isEqualTo(scenario == Scenario.EXISTING ? 0 : 1);
        assertThat(large.updates()).isEqualTo(scenario == Scenario.NEW ? 0 : 1);
    }

    @Test
    @DisplayName("混在点呼は入力値の全置換・既存IDと初回日時・新規行の既定値を維持する")
    void preservesRollCallColumnSemantics() throws Exception {
        LocalDate day = date.plusDays(9);
        Long operator = actors.get(Actor.HOMEROOM);
        DailyAttendanceRecordEntity before = tx.execute(s -> {
            Long id = insertDaily(teamAId, studentAId, day, AttendanceStatus.ABSENT, operator);
            var row = daily.findById(id).orElseThrow();
            row.applyUpdate(AttendanceStatus.ABSENT, AbsenceReason.SICK, LocalTime.of(8, 40), LocalTime.of(16, 5),
                    "以前の点呼", operator);
            row.updateLocation(AttendanceLocation.SICK_BAY, true);
            return row;
        });
        var storedBefore = daily.findById(before.getId()).orElseThrow();
        Long notice = tx.execute(s -> insertNotice(teamAId, classmateId, day));
        var fresh = entry(classmateId, "PARTIAL");
        fresh.put("absenceReason", "OTHER");
        fresh.put("arrivalTime", "08:45:00");
        fresh.put("leaveTime", "15:15:00");
        fresh.put("comment", "遅刻・早退");
        fresh.put("familyNoticeId", notice);

        mockMvc.perform(post("/api/v1/teams/{team}/attendance/daily/roll-call", teamAId)
                        .with(user(operator.toString())).contentType(MediaType.APPLICATION_JSON)
                        .content(json(entriesBody(day, entry(studentAId, "ATTENDING"), fresh))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.presentCount").value(2));

        var updated = daily.findById(before.getId()).orElseThrow();
        assertThat(updated.getStatus()).isEqualTo(AttendanceStatus.ATTENDING);
        assertThat(updated.getAttendanceLocation()).isEqualTo(AttendanceLocation.SICK_BAY);
        assertThat(updated.getLocationChangedDuringDay()).isTrue();
        assertThat(updated.getCreatedAt()).isEqualTo(storedBefore.getCreatedAt());
        assertThat(updated.getRecordedAt()).isEqualTo(storedBefore.getRecordedAt());
        assertThat(updated.getAbsenceReason()).isNull();
        assertThat(updated.getArrivalTime()).isNull();
        assertThat(updated.getLeaveTime()).isNull();
        assertThat(updated.getComment()).isNull();

        var inserted = daily.findByTeamIdAndStudentUserIdAndAttendanceDate(teamAId, classmateId, day).orElseThrow();
        assertThat(inserted.getStatus()).isEqualTo(AttendanceStatus.PARTIAL);
        assertThat(inserted.getAttendanceLocation()).isEqualTo(AttendanceLocation.CLASSROOM);
        assertThat(inserted.getLocationChangedDuringDay()).isFalse();
        assertThat(inserted.getAbsenceReason()).isEqualTo(AbsenceReason.OTHER);
        assertThat(inserted.getArrivalTime()).isEqualTo(LocalTime.of(8, 45));
        assertThat(inserted.getLeaveTime()).isEqualTo(LocalTime.of(15, 15));
        assertThat(inserted.getComment()).isEqualTo("遅刻・早退");
        assertThat(inserted.getFamilyNoticeId()).isEqualTo(notice);
        assertThat(inserted.getCreatedAt()).isNotNull().isEqualTo(inserted.getUpdatedAt());
        assertThat(inserted.getRecordedAt()).isEqualTo(inserted.getCreatedAt());
        // JVM の既定タイムゾーンを経由せず、DB に保存された生の日時が UTC の現在時刻と一致することを確かめる。
        assertThat(tx.<Long>execute(s -> count("""
                SELECT COUNT(*) FROM daily_attendance_records
                WHERE id IN (?1, ?2)
                  AND updated_at BETWEEN TIMESTAMPADD(MINUTE, -2, UTC_TIMESTAMP()) AND UTC_TIMESTAMP()
                """, updated.getId(), inserted.getId()))).isEqualTo(2L);
    }

    private StatementCounts saveAndCount(LocalDate day, List<Long> students, Scenario scenario) throws Exception {
        int existingCount = switch (scenario) {
            case NEW -> 0;
            case EXISTING -> students.size();
            case MIXED -> students.size() / 2;
        };
        Long operator = actors.get(Actor.HOMEROOM);
        Map<Long, Long> existingIds = tx.execute(s -> {
            Map<Long, Long> ids = new HashMap<>();
            for (Long student : students.subList(0, existingCount)) {
                ids.put(student, insertDaily(teamAId, student, day, AttendanceStatus.UNDECIDED, operator));
            }
            return ids;
        });

        var entries = students.stream().map(student -> entry(student, "ATTENDING")).toList();
        StatementCounts counts;
        // DB 設定を変更するのは専用 Testcontainer のみ。並行試験の SQL を収集しないよう Isolated で実行する。
        try (Connection observer = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             var command = observer.createStatement()) {
            boolean wasEnabled;
            String oldOutput;
            try (var original = command.executeQuery("SELECT @@GLOBAL.general_log, @@GLOBAL.log_output")) {
                assertThat(original.next()).isTrue();
                wasEnabled = original.getBoolean(1);
                oldOutput = original.getString(2);
            }
            try {
                command.execute("SET GLOBAL log_output = 'TABLE'");
                command.execute("SET GLOBAL general_log = ON");
                command.execute("SET @roll_call_measure_start = CURRENT_TIMESTAMP(6)");

                mockMvc.perform(post("/api/v1/teams/{team}/attendance/daily/roll-call", teamAId)
                                .with(user(operator.toString())).contentType(MediaType.APPLICATION_JSON)
                                .content(json(Map.of("attendanceDate", day.toString(), "entries", entries))))
                        .andExpect(status().isCreated())
                        .andExpect(jsonPath("$.data.totalCount").value(students.size()))
                        .andExpect(jsonPath("$.data.presentCount").value(students.size()));

                counts = countStatements(observer, day);
            } finally {
                command.execute("SET GLOBAL general_log = OFF");
                try (var restore = observer.prepareStatement("SET GLOBAL log_output = ?")) {
                    restore.setString(1, oldOutput);
                    restore.execute();
                }
                if (wasEnabled) {
                    command.execute("SET GLOBAL general_log = ON");
                }
            }
        }

        var rows = tx.execute(s -> daily.findByTeamIdAndAttendanceDate(teamAId, day));
        assertThat(rows).hasSize(students.size()).allSatisfy(row -> {
            assertThat(row.getStatus()).isEqualTo(AttendanceStatus.ATTENDING);
            assertThat(row.getRecordedBy()).isEqualTo(operator);
            assertThat(row.getId()).isPositive();
            if (existingIds.containsKey(row.getStudentUserId())) {
                assertThat(row.getId()).isEqualTo(existingIds.get(row.getStudentUserId()));
            }
        });
        return counts;
    }

    private static StatementCounts countStatements(Connection observer, LocalDate day) throws SQLException {
        List<LoggedStatement> statements = new ArrayList<>();
        try (var command = observer.createStatement();
             var rows = command.executeQuery("""
                     SELECT thread_id, CONVERT(argument USING utf8mb4)
                     FROM mysql.general_log
                     WHERE event_time >= @roll_call_measure_start AND command_type IN ('Query', 'Execute')
                     ORDER BY event_time
                     """)) {
            while (rows.next()) {
                statements.add(new LoggedStatement(rows.getLong(1), rows.getString(2).toLowerCase(Locale.ROOT)));
            }
        }
        // 対象日を読む実文から接続を特定し、同じ接続でもコミット後に走る通知は除外する。
        LoggedStatement firstAttendanceRead = statements.stream()
                .filter(statement -> statement.isAttendanceStatement() && statement.sql().contains(day.toString()))
                .findFirst().orElseThrow(() -> new AssertionError("MySQL に対象日の出欠 SQL が届いていません"));
        List<String> attendance = statements.stream()
                .dropWhile(statement -> statement != firstAttendanceRead)
                .filter(statement -> statement.connection() == firstAttendanceRead.connection())
                .takeWhile(statement -> !statement.sql().equals("commit"))
                .filter(LoggedStatement::isAttendanceStatement)
                .map(LoggedStatement::sql).toList();
        return new StatementCounts(countPrefix(attendance, "select"), countPrefix(attendance, "insert"),
                countPrefix(attendance, "update"));
    }

    private static long countPrefix(List<String> statements, String prefix) {
        return statements.stream().filter(sql -> sql.stripLeading().startsWith(prefix + " ")).count();
    }

    private record LoggedStatement(long connection, String sql) {
        boolean isAttendanceStatement() {
            return sql.contains("daily_attendance_records");
        }
    }

    private record StatementCounts(long selects, long inserts, long updates) {}

    enum Scenario { NEW, EXISTING, MIXED }
}
