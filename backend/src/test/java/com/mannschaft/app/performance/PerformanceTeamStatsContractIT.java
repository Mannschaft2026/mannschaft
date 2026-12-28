package com.mannschaft.app.performance;

import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.performance.entity.PerformanceMetricEntity;
import com.mannschaft.app.performance.entity.PerformanceRecordEntity;
import com.mannschaft.app.performance.repository.PerformanceMetricRepository;
import com.mannschaft.app.performance.repository.PerformanceRecordRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.TeamScopeFixture;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * F07.2 チーム統計の画面契約（実 Security・実 MySQL）: 最高記録 {@code teamBest}・件数 {@code recordCount} と、
 * メンバー非公開の指標を管理者以外へ出さないこと。
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("F07.2 チーム統計の画面契約（最高記録・件数・非公開指標）")
class PerformanceTeamStatsContractIT extends AbstractMySqlIntegrationTest {

    private static final String STATS = "/api/v1/teams/{teamId}/performance/stats";

    @Autowired private MockMvc mockMvc;
    @Autowired private PerformanceMetricRepository metricRepository;
    @Autowired private PerformanceRecordRepository recordRepository;
    @PersistenceContext private EntityManager em;

    private TeamScopeFixture fx;

    @BeforeEach
    void setUp() {
        fx = new TeamScopeFixture(em, null);
    }

    @Test
    @DisplayName("teamBest は最大（MIN 指標は最小・LATEST は null）、recordCount は期間内の件数")
    void teamBest_and_recordCount() throws Exception {
        for (AggregationType type : AggregationType.values()) {
            Long metric = metric(type.name(), type, true);
            record(metric, fx.member, "12.5", 3);
            record(metric, fx.otherMember, "30", 2);
            record(metric, fx.member, "7.25", 1);
            record(metric, fx.member, "999", 400); // 既定の期間（直近 3 か月）の外
        }
        MvcResult result = stats(fx.admin, null, 200);
        for (AggregationType type : AggregationType.values()) {
            Map<String, Object> metric = metricOf(result, type.name());
            assertThat(metric).as(type.name()).containsKeys("teamBest", "recordCount");
            assertThat(metric.get("recordCount")).as(type.name()).isEqualTo(3);
            Object best = metric.get("teamBest");
            switch (type) {
                case LATEST -> assertThat(best).isNull();
                case MIN -> assertThat(new BigDecimal(best.toString())).isEqualByComparingTo("7.25");
                default -> assertThat(new BigDecimal(best.toString())).as(type.name()).isEqualByComparingTo("30");
            }
        }
    }

    @Test
    @DisplayName("記録 0 件の指標は teamBest=null・recordCount=0")
    void noRecords() throws Exception {
        metric("記録なし", AggregationType.SUM, true);
        Map<String, Object> metric = metricOf(stats(fx.member, null, 200), "記録なし");
        assertThat(metric).containsEntry("teamBest", null).containsEntry("recordCount", 0);
    }

    @Test
    @DisplayName("最高記録・件数のための照会を増やさない（記録の照会は指標 1 つにつき 1 回のまま）")
    void noExtraQuery() throws Exception {
        Long metric = metric("照会", AggregationType.MAX, true);
        record(metric, fx.member, "1", 1);
        em.flush();
        em.clear();
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
            assertThat(metricOf(stats(fx.admin, null, 200), "照会")).containsEntry("recordCount", 1);
            assertThat(capture.capturedSqls().stream().filter(s -> s.contains("from performance_records "))).hasSize(1);
        }
    }

    @Test
    @DisplayName("メンバー非公開の指標: 管理者には出し、正式メンバー（チーム所属の SYSTEM_ADMIN を含む）には出さない")
    void hiddenMetric_onlyForAdmins() throws Exception {
        metric("公開", AggregationType.SUM, true);
        Long hidden = metric("非公開", AggregationType.SUM, false);
        record(hidden, fx.member, "5", 1);

        assertThat(names(stats(fx.admin, null, 200))).containsExactlyInAnyOrder("公開", "非公開");
        assertThat(names(stats(fx.admin, hidden, 200))).containsExactly("非公開");
        for (Long actor : List.of(fx.member, fx.systemAdminMember)) {
            assertThat(names(stats(actor, null, 200))).containsExactly("公開");
            assertThat(names(stats(actor, hidden, 200))).isEmpty();
        }
    }

    @Test
    @DisplayName("サポーター・他チームの ADMIN・無所属の SYSTEM_ADMIN は 403 COMMON_002（非公開の指標を指定しても同じ）")
    void supporterAndOutsiders_areForbidden() throws Exception {
        Long hidden = metric("非公開", AggregationType.SUM, false);
        for (Long actor : List.of(fx.supporter, fx.teamBAdmin, fx.systemAdmin)) {
            assertThat((String) JsonPath.read(text(stats(actor, null, 403)), "$.error.code")).isEqualTo("COMMON_002");
            assertThat((String) JsonPath.read(text(stats(actor, hidden, 403)), "$.error.code")).isEqualTo("COMMON_002");
        }
    }

    private Long metric(String name, AggregationType type, boolean visible) {
        return metricRepository.saveAndFlush(PerformanceMetricEntity.builder().teamId(fx.teamA).name(name).unit("km")
                .dataType(MetricDataType.DECIMAL).aggregationType(type).isVisibleToMembers(visible).build()).getId();
    }

    private void record(Long metricId, Long userId, String value, int daysAgo) {
        recordRepository.saveAndFlush(PerformanceRecordEntity.builder().metricId(metricId).userId(userId)
                .recordedDate(LocalDate.now().minusDays(daysAgo)).value(new BigDecimal(value))
                .source(RecordSource.ADMIN).recordedBy(fx.admin).build());
    }

    private MvcResult stats(Long actor, Long metricId, int expectedStatus) throws Exception {
        var request = get(STATS, fx.teamA).with(user(actor.toString()));
        MvcResult result = mockMvc.perform(metricId == null ? request : request.param("metricId", metricId.toString()))
                .andReturn();
        assertThat(result.getResponse().getStatus()).as(text(result)).isEqualTo(expectedStatus);
        return result;
    }

    private static List<String> names(MvcResult result) throws Exception {
        return JsonPath.read(text(result), "$.data.metrics[*].name");
    }

    private static Map<String, Object> metricOf(MvcResult result, String name) throws Exception {
        List<Map<String, Object>> metrics = JsonPath.read(text(result), "$.data.metrics");
        return metrics.stream().filter(m -> name.equals(m.get("name"))).findFirst().orElseThrow();
    }

    private static String text(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }
}
