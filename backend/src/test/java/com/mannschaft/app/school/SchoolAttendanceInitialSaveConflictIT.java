package com.mannschaft.app.school;

import com.mannschaft.app.school.repository.DailyAttendanceRecordRepository;
import com.mannschaft.app.school.repository.PeriodAttendanceRecordRepository;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.framework.Advised;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-260930-2346 AC5: 初回登録競合を実MySQLの空読み直後に固定する。
 * 既存Spring AOPプロキシへ試験中だけ観測adviceを追加し、本物の検索完了後に同期する。
 * BeanOverrideと専用contextは作らず、結果・例外を変更しない。adviceはfinallyで必ず除去する。
 * 外側のテストTXを使わず、独立したHTTP保存のcommit/rollback後の行を別TXで読む。
 * 共有プロキシの観測中は他クラスをIsolatedで、当クラスのケースをSAME_THREADで隔離する。
 */
@Isolated
@Execution(ExecutionMode.SAME_THREAD)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-260930-2346 初回登録競合")
class SchoolAttendanceInitialSaveConflictIT extends SchoolAttendanceAuthzFixture {
    @Autowired
    private TransactionTemplate tx;
    @Autowired
    private DailyAttendanceRecordRepository daily;
    @Autowired
    private PeriodAttendanceRecordRepository periods;

    @BeforeAll
    static void prepareProductionUniqueKeys(@Autowired JdbcTemplate jdbc) {
        // 共通test profileはHibernate DDLのため、V18の日次・時限一意制約をTX外で補完する。
        // ShiftHourlyRateScopeContractITと同じ方式で、本番と同名・同列の制約だけを作る。
        prepareUniqueKey(jdbc, "daily_attendance_records", "uq_dar",
                "team_id, student_user_id, attendance_date");
        prepareUniqueKey(jdbc, "period_attendance_records", "uq_par",
                "team_id, student_user_id, attendance_date, period_number");
    }

    private static void prepareUniqueKey(JdbcTemplate jdbc, String table, String key, String columns) {
        Integer columnCount = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.statistics "
                + "WHERE table_schema=DATABASE() AND table_name=? AND index_name=? AND non_unique=0",
                Integer.class, table, key);
        if (columnCount == 0) {
            jdbc.execute("CREATE UNIQUE INDEX " + key + " ON " + table + " (" + columns + ")");
        }
        assertThat(jdbc.queryForList("SELECT column_name FROM information_schema.statistics "
                + "WHERE table_schema=DATABASE() AND table_name=? AND index_name=? AND non_unique=0 ORDER BY seq_in_index",
                String.class, table, key)).containsExactly(columns.split(", "));
    }

    @BeforeEach
    void setUp() { tx.executeWithoutResult(s -> seedWorld()); }
    @AfterEach
    void tearDown() { tx.executeWithoutResult(s -> purgeWorld()); }

    @ParameterizedTest
    @ValueSource(strings = {"daily", "periods/1"})
    @DisplayName("両保存が実際に空を読んだ初回競合は片201片409・保存は勝者の一行だけ")
    void 初回競合は片方だけ保存して他方を四〇九にする(String scope) throws Exception {
        LocalDate day = date.plusDays(7);
        CyclicBarrier emptyReads = new CyclicBarrier(2);
        AtomicInteger reads = new AtomicInteger();
        Advised repository = (Advised) (scope.equals("daily") ? daily : periods);
        String methodName = scope.equals("daily") ? "findByTeamIdAndStudentUserIdAndAttendanceDate"
                : "findByTeamIdAndStudentUserIdAndAttendanceDateAndPeriodNumber";
        Object[] arguments = scope.equals("daily") ? new Object[]{teamAId, studentAId, day}
                : new Object[]{teamAId, studentAId, day, 1};
        MethodInterceptor synchronizeEmptyRead = invocation -> {
            Object result = invocation.proceed();
            if (invocation.getMethod().getName().equals(methodName)
                    && Arrays.equals(invocation.getArguments(), arguments)) {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
                assertThat((Optional<?>) result).as("本物のDB検索結果は初回の空").isEmpty();
                reads.incrementAndGet();
                emptyReads.await(20, TimeUnit.SECONDS);
            }
            return result;
        };
        repository.addAdvice(0, synchronizeEmptyRead);
        var executor = Executors.newFixedThreadPool(2);
        try {
            String route = scope.equals("daily") ? "daily/roll-call" : scope;
            var first = executor.submit(() -> save(route, day, "ATTENDING"));
            var second = executor.submit(() -> save(route, day, "UNDECIDED"));
            int a = first.get(60, TimeUnit.SECONDS);
            int b = second.get(60, TimeUnit.SECONDS);
            assertThat(reads.get()).as("両方の実検索を同期済み").isEqualTo(2);
            String table = scope.equals("daily") ? "daily_attendance_records" : "period_attendance_records";
            assertThat(tx.<Long>execute(s -> count("SELECT COUNT(*) FROM " + table
                    + " WHERE team_id=?1 AND student_user_id=?2 AND attendance_date=?3", teamAId, studentAId, day)))
                    .isEqualTo(1L);
            assertThat(List.of(a, b)).containsExactlyInAnyOrder(201, 409);
            assertThat(tx.<String>execute(s -> text("SELECT status FROM " + table
                    + " WHERE team_id=?1 AND student_user_id=?2 AND attendance_date=?3", teamAId, studentAId, day)))
                    .isEqualTo(a == 201 ? "ATTENDING" : "UNDECIDED");
        } finally {
            try {
                executor.shutdownNow();
                assertThat(executor.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
            } finally {
                assertThat(repository.removeAdvice(synchronizeEmptyRead)).as("観測adviceを必ず解除する").isTrue();
            }
        }
    }

    private int save(String route, LocalDate day, String status) throws Exception {
        return mockMvc.perform(post("/api/v1/teams/{t}/attendance/" + route, teamAId)
                .with(user(actors.get(Actor.HOMEROOM).toString())).contentType(MediaType.APPLICATION_JSON)
                .content(json(entriesBody(day, entry(studentAId, status))))).andReturn().getResponse().getStatus();
    }
}
