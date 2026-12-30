package com.mannschaft.app.performance;

import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.common.MembershipScopeQueryService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.performance.entity.PerformanceMetricEntity;
import com.mannschaft.app.performance.entity.PerformanceRecordEntity;
import com.mannschaft.app.performance.repository.PerformanceMetricRepository;
import com.mannschaft.app.performance.repository.PerformanceRecordRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.TeamScopeFixture;
import com.mannschaft.app.team.service.TeamService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * F07.2 {@code GET /api/v1/performance/me} の {@code aggregatedValue}（CMP-261224-1451。実 Security・実 MySQL）。
 * 指標の集計方法に合った自分の値を返し、既存の項目は変えない。削除したチームは返さない。
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("F07.2 自分の成績（集計済みの値・対象のチーム）")
class MyPerformanceAggregatedValueIT extends AbstractMySqlIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private PerformanceMetricRepository metricRepository;
    @Autowired private PerformanceRecordRepository recordRepository;
    @Autowired private TeamService teamService;
    @Autowired private MembershipScopeQueryService membershipScopeQueryService;
    @PersistenceContext private EntityManager em;

    private TeamScopeFixture fx;

    @BeforeEach
    void setUp() {
        fx = new TeamScopeFixture(em, null);
    }

    @ParameterizedTest(name = "{0} → {1}")
    @CsvSource({"SUM, 20, 2", "AVG, 5, 0.5", "MAX, 9, 0.9", "MIN, 2, 0.2", "LATEST, 4, 0.4"})
    @DisplayName("aggregatedValue は集計方法に合った値になり、達成率の元の値と一致する。合計・最新などの既存の項目は変わらない")
    void aggregatedValue_followsAggregationType(AggregationType type, BigDecimal expected, BigDecimal rate) throws Exception {
        Long metricId = metricRepository.saveAndFlush(PerformanceMetricEntity.builder().teamId(fx.teamA).name("距離")
                .unit("km").dataType(MetricDataType.DECIMAL).aggregationType(type).targetValue(BigDecimal.TEN)
                .isVisibleToMembers(true).isSelfRecordable(true).build()).getId();
        LocalDate today = LocalDate.now();
        record(metricId, fx.member, "9", today.minusDays(3));
        record(metricId, fx.member, "2", today.minusDays(2));
        record(metricId, fx.member, "5", today.minusDays(1));
        record(metricId, fx.member, "4", today);
        record(metricId, fx.otherMember, "100", today);
        em.clear();

        MockHttpServletResponse response = mockMvc.perform(get("/api/v1/performance/me")
                .with(user(fx.member.toString()))).andReturn().getResponse();
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(body).isEqualTo(200);

        assertThat(decimal(body, "aggregatedValue")).isEqualByComparingTo(expected);
        assertThat(decimal(body, "achievementRate")).isEqualByComparingTo(rate);
        assertThat(decimal(body, "total")).isEqualByComparingTo("20");
        assertThat(decimal(body, "latestValue")).isEqualByComparingTo("4");
        assertThat(decimal(body, "previousValue")).isEqualByComparingTo("5");
        assertThat(decimal(body, "recordCount")).isEqualByComparingTo("4");
    }

    @Test
    @DisplayName("teamId 省略: 記録があっても、削除したチームは返さない（削除しても在籍の行は残る）")
    void deletedTeam_isExcluded() throws Exception {
        fx.join(fx.member, fx.teamB, RoleKind.MEMBER);
        for (Long teamId : List.of(fx.teamA, fx.teamB)) {
            Long metricId = metricRepository.saveAndFlush(PerformanceMetricEntity.builder().teamId(teamId).name("距離")
                    .dataType(MetricDataType.DECIMAL).aggregationType(AggregationType.SUM)
                    .isVisibleToMembers(true).build()).getId();
            record(metricId, fx.member, "1", LocalDate.now());
        }
        assertThat(myTeamIds()).containsExactlyInAnyOrder(fx.teamA.intValue(), fx.teamB.intValue());

        teamService.deleteTeam(fx.teamA, fx.admin);
        em.flush();
        assertThat(membershipScopeQueryService.findActiveTeamIds(fx.member)).contains(fx.teamA);
        assertThat(myTeamIds()).containsExactly(fx.teamB.intValue());
    }

    private List<Integer> myTeamIds() throws Exception {
        em.clear();
        MockHttpServletResponse response = mockMvc.perform(get("/api/v1/performance/me")
                .with(user(fx.member.toString()))).andReturn().getResponse();
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(body).isEqualTo(200);
        return JsonPath.read(body, "$.data[*].teamId");
    }

    private void record(Long metricId, Long userId, String value, LocalDate date) {
        recordRepository.saveAndFlush(PerformanceRecordEntity.builder().metricId(metricId).userId(userId)
                .recordedDate(date).value(new BigDecimal(value))
                .source(RecordSource.ADMIN).recordedBy(fx.admin).build());
    }

    private static BigDecimal decimal(String body, String field) {
        return new BigDecimal(JsonPath.read(body, "$.data[0].metrics[0]." + field).toString());
    }
}
