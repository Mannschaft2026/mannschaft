package com.mannschaft.app.school;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** CMP-260930-2346: 実Securityフィルタ・実MySQL・実コミットを通す点呼開始候補の契約。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-260930-2346 点呼開始候補")
class SchoolAttendanceStartCandidatesIT extends SchoolAttendanceAuthzFixture {
    @Autowired
    private TransactionTemplate tx;
    @BeforeEach
    void setUp() { tx.executeWithoutResult(s -> seedWorld()); }
    @AfterEach
    void tearDown() { tx.executeWithoutResult(s -> purgeWorld()); }

    @ParameterizedTest
    @ValueSource(strings = {"daily", "periods/1", "periods/15"})
    @DisplayName("AC1/2: 記録がない日にも名前付き名簿とrecord:nullを返す")
    void 記録ゼロでも名前付き名簿を返す(String scope) throws Exception {
        JsonNode data = candidates(scope, date.plusDays(7));
        assertThat(data.path("page").asInt()).isZero();
        assertThat(data.path("size").asInt()).isEqualTo(50);
        assertThat(data.path("total").asInt()).isGreaterThan(0);
        JsonNode student = findStudent(data, studentAId);
        assertThat(student.path("displayName").asText()).isNotBlank();
        assertThat(student.has("record")).isTrue();
        assertThat(student.path("record").isNull()).isTrue();
    }
    @ParameterizedTest
    @ValueSource(strings = {"daily", "periods/1", "periods/15"})
    @DisplayName("AC1/2: 初回の一人だけを保存し再取得でUNDECIDEDと未記録を区別する")
    void 初回保存後の再取得で未記録と未定を区別する(String scope) throws Exception {
        LocalDate day = date.plusDays(7);
        JsonNode before = candidates(scope, day);
        assertThat(findStudent(before, studentAId).path("record").isNull()).isTrue();
        String save = scope.equals("daily") ? "daily/roll-call" : scope;
        MvcResult saved = mockMvc.perform(post("/api/v1/teams/{t}/attendance/" + save, teamAId)
                .with(user(actors.get(Actor.HOMEROOM).toString())).contentType(MediaType.APPLICATION_JSON)
                .content(json(entriesBody(day, entry(studentAId, "UNDECIDED"))))).andReturn();
        assertThat(saved.getResponse().getStatus()).as(saved.getResponse().getContentAsString()).isEqualTo(201);
        JsonNode after = candidates(scope, day);
        assertThat(findStudent(after, studentAId).path("record").path("status").asText()).isEqualTo("UNDECIDED");
        assertThat(findStudent(after, classmateId).path("record").isNull()).isTrue();
        String table = scope.equals("daily") ? "daily_attendance_records" : "period_attendance_records";
        assertThat(tx.<Long>execute(s -> count("SELECT COUNT(*) FROM " + table + " WHERE team_id=?1 AND attendance_date=?2", teamAId, day)))
                .isEqualTo(1L);
    }

    @ParameterizedTest
    @EnumSource(Actor.class)
    @DisplayName("AC4: 開始候補は実フィルタを通して記録権限のみに許可する")
    void 開始候補は記録権限のみ許可する(Actor actor) throws Exception {
        for (String scope : List.of("daily", "periods/1")) {
            MvcResult result = mockMvc.perform(get("/api/v1/teams/{t}/attendance/" + scope + "/start-candidates", teamAId)
                    .param("date", date.plusDays(7).toString()).with(user(actors.get(actor).toString()))).andReturn();
            assertThat(result.getResponse().getStatus()).as(actor + " " + scope)
                    .isEqualTo(REGISTER.contains(actor) ? 200 : 403);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"daily", "periods/1"})
    @DisplayName("AC4: 未認証は401・閲覧委任者の既存閲覧は200")
    void 未認証を拒否し既存閲覧委任は維持する(String scope) throws Exception {
        String base = "/api/v1/teams/" + teamAId + "/attendance/" + scope;
        assertThat(mockMvc.perform(get(base + "/start-candidates").param("date", date.toString()))
                .andReturn().getResponse().getStatus()).isEqualTo(401);
        String read = scope.equals("daily") ? base : base + "/candidates";
        assertThat(mockMvc.perform(get(read).param("date", date.toString())
                .with(user(actors.get(Actor.DELEGATE).toString()))).andReturn().getResponse().getStatus()).isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"daily", "periods/1"})
    @DisplayName("AC2/6: 必須日付とページ境界を400で拒否する")
    void 必須日付とページ境界を検証する(String scope) throws Exception {
        String base = "/api/v1/teams/" + teamAId + "/attendance/" + scope + "/start-candidates";
        for (String query : List.of("", "?date=invalid", "?date=" + date + "&page=-1",
                "?date=" + date + "&size=0", "?date=" + date + "&size=201")) {
            assertThat(mockMvc.perform(get(base + query).with(user(actors.get(Actor.HOMEROOM).toString())))
                    .andReturn().getResponse().getStatus()).as(query).isEqualTo(400);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 16})
    void 時限の範囲外は拒否する(int period) throws Exception {
        assertThat(mockMvc.perform(get("/api/v1/teams/{t}/attendance/periods/{p}/start-candidates", teamAId, period)
                .param("date", date.toString()).with(user(actors.get(Actor.HOMEROOM).toString())))
                .andReturn().getResponse().getStatus()).isEqualTo(400);
    }

    @ParameterizedTest
    @ValueSource(strings = {"daily", "periods/1"})
    @DisplayName("AC3: 記録者自身も在籍しない空名簿を空のページとして返す")
    void 空名簿は空ページを返す(String scope) throws Exception {
        tx.executeWithoutResult(s -> em.createNativeQuery("DELETE FROM memberships WHERE scope_type='TEAM' AND scope_id=:team")
                .setParameter("team", teamAId).executeUpdate());
        // ADMINはuser_rolesで許可され、名簿が空でも取得できる。
        MvcResult result = mockMvc.perform(get("/api/v1/teams/{t}/attendance/" + scope + "/start-candidates", teamAId)
                .param("date", date.toString()).with(user(actors.get(Actor.ADMIN).toString()))).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
        assertThat(data.path("total").asInt()).isZero();
        assertThat(data.path("items").size()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"daily", "periods/1"})
    @DisplayName("AC6: 200人超の現在名簿はID順で欠落重複なく全ページへ到達する")
    void 二百人超の名簿を安定順で全件取得する(String scope) throws Exception {
        tx.executeWithoutResult(s -> {
            for (int i = 0; i < 201; i++) { addMember(newUser("page-" + i), teamAId); }
        });
        List<Long> expected = tx.execute(s -> em.createQuery(
                "select m.userId from MembershipEntity m where m.scopeId=:team and m.scopeType=com.mannschaft.app.membership.domain.ScopeType.TEAM and m.leftAt is null and m.archivedAt is null order by m.userId", Long.class)
                .setParameter("team", teamAId).getResultList());
        List<Long> actual = new ArrayList<>();
        for (int page = 0; page * 200 < expected.size(); page++) {
            MvcResult result = mockMvc.perform(get("/api/v1/teams/{t}/attendance/" + scope + "/start-candidates", teamAId)
                    .param("date", date.minusDays(100).toString()).param("page", String.valueOf(page)).param("size", "200")
                    .with(user(actors.get(Actor.ADMIN).toString()))).andReturn();
            assertThat(result.getResponse().getStatus()).isEqualTo(200);
            JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
            assertThat(data.path("total").asInt()).isEqualTo(expected.size());
            assertThat(data.path("page").asInt()).isEqualTo(page);
            assertThat(data.path("size").asInt()).isEqualTo(200);
            data.path("items").forEach(item -> actual.add(item.path("studentUserId").asLong()));
        }
        assertThat(actual).containsExactlyElementsOf(expected);
        MvcResult beyondJpaOffset = mockMvc.perform(get("/api/v1/teams/{t}/attendance/" + scope + "/start-candidates", teamAId)
                .param("date", date.toString()).param("page", "10737419").param("size", "200")
                .with(user(actors.get(Actor.ADMIN).toString()))).andReturn();
        assertThat(beyondJpaOffset.getResponse().getStatus()).isEqualTo(200);
        JsonNode beyond = objectMapper.readTree(beyondJpaOffset.getResponse().getContentAsString()).path("data");
        assertThat(beyond.path("items").size()).isZero();
        assertThat(beyond.path("total").asInt()).isEqualTo(expected.size());
        assertThat(beyond.path("page").asInt()).isEqualTo(10737419);
        assertThat(beyond.path("size").asInt()).isEqualTo(200);
        // 同じ名簿の1人ページと200人ページを比べ、候補単位の追加問い合わせを防ぐ。
        int smallQueries = pageQueryCount(scope, 1);
        int largeQueries = pageQueryCount(scope, 200);
        assertThat(smallQueries).as("実SQLが捕捉できている").isPositive();
        assertThat(largeQueries).as("1人=%d本、200人=%d本", smallQueries, largeQueries)
                .isLessThanOrEqualTo(smallQueries + 1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"daily", "periods/1"})
    @DisplayName("AC2/6: 保存済み内容を復元し、候補取得は出欠・通知・移動記録を増やさない")
    void 既存内容を復元し読み取りの副作用を発生させない(String scope) throws Exception {
        LocalDate day = date.plusDays(7);
        tx.executeWithoutResult(s -> {
            em.persist(com.mannschaft.app.school.entity.DailyAttendanceRecordEntity.builder()
                    .teamId(teamAId).studentUserId(studentAId).attendanceDate(day)
                    .status(com.mannschaft.app.schedule.AttendanceStatus.PARTIAL)
                    .absenceReason(com.mannschaft.app.school.entity.AbsenceReason.SICK)
                    .arrivalTime(java.time.LocalTime.of(9, 15)).leaveTime(java.time.LocalTime.of(14, 30))
                    .comment("朝の記録").recordedBy(actors.get(Actor.HOMEROOM)).build());
            em.persist(com.mannschaft.app.school.entity.PeriodAttendanceRecordEntity.builder()
                    .teamId(teamAId).studentUserId(studentAId).attendanceDate(day).periodNumber(1).subjectName("試練科目")
                    .status(com.mannschaft.app.schedule.AttendanceStatus.PARTIAL).lateMinutes(12)
                    .comment("時限の記録").recordedBy(actors.get(Actor.HOMEROOM)).build());
        });
        List<Long> before = sideEffectCounts();
        JsonNode student = findStudent(candidates(scope, day), studentAId);
        JsonNode record = student.path("record");
        assertThat(record.path("status").asText()).isEqualTo("PARTIAL");
        assertThat(record.path("id").asLong()).isPositive();
        if (scope.equals("daily")) {
            assertThat(record.path("absenceReason").asText()).isEqualTo("SICK");
            assertThat(record.path("arrivalTime").asText()).startsWith("09:15");
            assertThat(record.path("leaveTime").asText()).startsWith("14:30");
            assertThat(record.path("comment").asText()).isEqualTo("朝の記録");
        } else {
            assertThat(record.path("lateMinutes").asInt()).isEqualTo(12);
            assertThat(record.path("comment").asText()).isEqualTo("時限の記録");
            assertThat(student.has("previousPeriodStatus")).isTrue();
            assertThat(student.path("previousPeriodStatus").isNull()).isTrue();
            assertThat(student.path("dailyStatus").asText()).isEqualTo("PARTIAL");
        }
        assertThat(sideEffectCounts()).containsExactlyElementsOf(before);
    }

    @Test
    @DisplayName("AC2: 第十五時限へ日次と第十四時限の状態を付与する")
    void 第十五時限に日次と前時限の状態を付ける() throws Exception {
        tx.executeWithoutResult(s -> insertPeriod(teamAId, studentAId, date, 14,
                com.mannschaft.app.schedule.AttendanceStatus.ABSENT, actors.get(Actor.HOMEROOM)));
        JsonNode student = findStudent(candidates("periods/15", date), studentAId);
        assertThat(student.path("dailyStatus").asText()).isEqualTo("ATTENDING");
        assertThat(student.path("previousPeriodStatus").asText()).isEqualTo("ABSENT");
        assertThat(student.path("record").isNull()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"daily", "periods/1"})
    @DisplayName("AC6: アーカイブ・脱退済みを除外し、未記録の現役サポーターと教員も含む")
    void アーカイブと脱退済みを除外する(String scope) throws Exception {
        tx.executeWithoutResult(s -> {
            em.createNativeQuery("UPDATE memberships SET archived_at=UTC_TIMESTAMP(), archive_reason='RELOCATED', archive_expires_at=DATE_ADD(UTC_TIMESTAMP(), INTERVAL 1 YEAR) WHERE user_id=:user AND scope_type='TEAM' AND scope_id=:team")
                    .setParameter("user", studentAId).setParameter("team", teamAId).executeUpdate();
            em.createNativeQuery("UPDATE memberships SET left_at=UTC_TIMESTAMP(), left_trigger='SELF' WHERE user_id=:user AND scope_type='TEAM' AND scope_id=:team")
                    .setParameter("user", classmateId).setParameter("team", teamAId).executeUpdate();
        });
        JsonNode data = candidates(scope, date.plusDays(7));
        List<Long> ids = new ArrayList<>();
        data.path("items").forEach(item -> ids.add(item.path("studentUserId").asLong()));
        assertThat(ids).doesNotContain(studentAId, classmateId, strayUserId)
                .contains(actors.get(Actor.SUPPORTER), actors.get(Actor.HOMEROOM));
    }

    private List<Long> sideEffectCounts() {
        return tx.execute(s -> List.of(
                count("SELECT COUNT(*) FROM daily_attendance_records WHERE team_id=?1", teamAId),
                count("SELECT COUNT(*) FROM period_attendance_records WHERE team_id=?1", teamAId),
                count("SELECT COUNT(*) FROM attendance_transition_alerts WHERE team_id=?1", teamAId),
                count("SELECT COUNT(*) FROM attendance_location_changes WHERE team_id=?1", teamAId),
                count("SELECT COUNT(*) FROM notifications WHERE user_id=?1", studentAId)));
    }

    private int pageQueryCount(String scope, int size) throws Exception {
        try (var capture = com.mannschaft.app.common.visibility.perf.SqlIntentCounter.captureCurrentThread()) {
            MvcResult result = mockMvc.perform(get("/api/v1/teams/{t}/attendance/" + scope + "/start-candidates", teamAId)
                    .param("date", date.minusDays(100).toString()).param("size", String.valueOf(size))
                    .with(user(actors.get(Actor.ADMIN).toString()))).andReturn();
            assertThat(result.getResponse().getStatus()).isEqualTo(200);
            return capture.totalCount();
        }
    }

    private JsonNode candidates(String scope, LocalDate day) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/teams/{t}/attendance/" + scope + "/start-candidates", teamAId)
                .param("date", day.toString()).with(user(actors.get(Actor.HOMEROOM).toString()))).andReturn();
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString()).isEqualTo(200);
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
    }
    private JsonNode findStudent(JsonNode data, Long id) {
        for (JsonNode item : data.path("items")) {
            if (item.path("studentUserId").asLong() == id) { return item; }
        }
        throw new AssertionError("候補に対象者がいない: " + id + " / " + data);
    }
}
