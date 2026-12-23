package com.mannschaft.app.school;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.schedule.AttendanceStatus;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class SchoolAttendancePeriodCandidatesQueryCountIT extends SchoolAttendanceAuthzFixture {
    @Autowired
    private TransactionTemplate tx;

    @BeforeEach
    void setUp() {
        tx.executeWithoutResult(status -> seedWorld());
    }

    @AfterEach
    void tearDown() {
        tx.executeWithoutResult(status -> purgeWorld());
    }

    @Test
    void candidateCountsOfOneAndTwoHundredUseTwoPeriodSelects() throws Exception {
        LocalDate smallDay = date.plusDays(1);
        LocalDate largeDay = date.plusDays(2);
        Map<Long, String> expected = new HashMap<>();
        tx.executeWithoutResult(status -> {
            Long teacher = actors.get(Actor.HOMEROOM);
            insertPeriod(teamAId, studentAId, smallDay, 1, AttendanceStatus.ATTENDING, teacher);
            insertPeriod(teamAId, studentAId, smallDay, 2, AttendanceStatus.UNDECIDED, teacher);
            for (int i = 0; i < 199; i++) {
                Long student = newUser("period-count-" + i);
                addMember(student, teamAId);
                insertPeriod(teamAId, student, largeDay, 2, AttendanceStatus.UNDECIDED, teacher);
                if (i % 2 == 0) {
                    insertPeriod(teamAId, student, largeDay, 1, AttendanceStatus.ABSENT, teacher);
                    expected.put(student, "ABSENT");
                } else {
                    expected.put(student, null);
                }
            }
            // 前時限だけにいる生徒は候補にはならない。
            insertPeriod(teamAId, classmateId, largeDay, 1, AttendanceStatus.ATTENDING, teacher);
            insertPeriod(teamAId, dualStudentId, largeDay, 2, AttendanceStatus.UNDECIDED, teacher);
            // 直前時限が別学級または別日にだけ存在する生徒も確認する。
            insertPeriod(teamBId, dualStudentId, largeDay, 1, AttendanceStatus.ATTENDING,
                    actors.get(Actor.OTHER_CLASS_HOMEROOM));
            insertPeriod(teamAId, dualStudentId, largeDay.plusDays(1), 1, AttendanceStatus.ATTENDING, teacher);
            expected.put(dualStudentId, null);
        });

        CandidateResult small = candidates(smallDay, 2);
        CandidateResult large = candidates(largeDay, 2);
        assertThat(small.candidates().size()).isEqualTo(1);
        assertThat(small.candidates().get(0).path("studentUserId").asLong()).isEqualTo(studentAId);
        assertThat(small.candidates().get(0).path("previousPeriodStatus").asText()).isEqualTo("ATTENDING");
        assertThat(large.candidates().size()).isEqualTo(200);
        Map<Long, String> actual = new HashMap<>();
        for (JsonNode candidate : large.candidates()) {
            JsonNode previousStatus = candidate.get("previousPeriodStatus");
            assertThat(previousStatus).isNotNull();
            actual.put(candidate.path("studentUserId").asLong(), previousStatus.asText(null));
        }
        assertThat(actual).containsExactlyInAnyOrderEntriesOf(expected);
        assertThat(small.selectCount()).isEqualTo(2);
        assertThat(large.selectCount()).as("当該時限と直前時限のSELECT数").isEqualTo(small.selectCount());
    }

    @Test
    void firstPeriodDoesNotLookUpPreviousStatus() throws Exception {
        CandidateResult first = candidates(date, 1);
        assertThat(first.candidates().size()).isEqualTo(1);
        assertThat(first.candidates().get(0).path("studentUserId").asLong()).isEqualTo(studentAId);
        assertThat(first.candidates().get(0).path("previousPeriodStatus").isNull()).isTrue();
        assertThat(first.selectCount()).isEqualTo(1);
    }

    @Test
    void emptyPeriodDoesNotLookUpPreviousPeriod() throws Exception {
        CandidateResult empty = candidates(date, 2);
        assertThat(empty.candidates().isArray()).isTrue();
        assertThat(empty.candidates().isEmpty()).isTrue();
        assertThat(empty.selectCount()).isEqualTo(1);
    }

    private CandidateResult candidates(LocalDate day, int periodNumber) throws Exception {
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            MvcResult result = mockMvc.perform(get("/api/v1/teams/{t}/attendance/periods/{p}/candidates",
                            teamAId, periodNumber).param("date", day.toString())
                    .with(user(actors.get(Actor.DELEGATE).toString()))).andReturn();
            assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString()).isEqualTo(200);
            JsonNode candidates = objectMapper.readTree(result.getResponse().getContentAsString()).path("data")
                    .path("candidates");
            long selectCount = capture.capturedSqls().stream()
                    .map(sql -> sql.stripLeading().toLowerCase(Locale.ROOT))
                    .filter(sql -> sql.startsWith("select ") && sql.contains("period_attendance_records"))
                    .count();
            return new CandidateResult(candidates, selectCount);
        }
    }

    private record CandidateResult(JsonNode candidates, long selectCount) {}
}
