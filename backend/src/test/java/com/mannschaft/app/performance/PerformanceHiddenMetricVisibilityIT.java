package com.mannschaft.app.performance;

import com.jayway.jsonpath.JsonPath;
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
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * F07.2「メンバー非公開の指標」（{@code is_visible_to_members = false}）が、チーム統計以外の閲覧経路からも
 * 管理者以外へ漏れないこと（実 Security・実 MySQL。チーム統計は {@link PerformanceTeamStatsContractIT}、
 * 誰の記録を見られるかは {@link PerformanceViewerScopeIT}）。
 *
 * <p>指標は 3 つ: 「公開」、「非公開」、「非公開の自己記録」（非公開だが本人が記録を入力できる）。
 * 記録はどの指標にも一般メンバー本人（member）の 1 件がある。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("F07.2 メンバー非公開の指標を管理者以外へ出さない（全閲覧経路）")
class PerformanceHiddenMetricVisibilityIT extends AbstractMySqlIntegrationTest {

    private static final Long SCHEDULE_ID = 910_001L;
    private static final Long ACTIVITY_ID = 920_001L;
    private static final String TEAM = "/api/v1/teams/{teamId}";

    @Autowired private MockMvc mockMvc;
    @Autowired private PerformanceMetricRepository metricRepository;
    @Autowired private PerformanceRecordRepository recordRepository;
    @PersistenceContext private EntityManager em;

    private TeamScopeFixture fx;
    private Long visible;
    private Long hidden;
    private Long hiddenSelfRecordable;

    @BeforeEach
    void setUp() {
        fx = new TeamScopeFixture(em, null);
        visible = metric("公開", true, false);
        hidden = metric("非公開", false, false);
        hiddenSelfRecordable = metric("非公開の自己記録", false, true);
        for (Long metricId : List.of(visible, hidden, hiddenSelfRecordable)) {
            recordRepository.saveAndFlush(record(metricId));
        }
        em.clear();
    }

    @Test
    @DisplayName("メンバー別成績: 管理者と本人には全指標、それ以外の閲覧者は 403")
    void memberPerformance() throws Exception {
        String path = TEAM + "/members/" + fx.member + "/performance";
        for (Long viewer : List.of(fx.admin, fx.member)) {
            assertThat(names(call(viewer, path), "$.data.metrics[*].name"))
                    .containsExactlyInAnyOrder("公開", "非公開", "非公開の自己記録");
        }
        for (Long viewer : List.of(fx.otherMember, fx.supporter, fx.systemAdminMember)) {
            assertForbidden(viewer, path);
        }
    }

    @Test
    @DisplayName("自分の成績（/performance/me）: 本人の記録は非公開の指標も含めて従来どおり返す")
    void myPerformance_unchanged() throws Exception {
        assertThat(names(call(fx.member, "/api/v1/performance/me?teamId={teamId}"), "$.data[0].metrics[*].name"))
                .containsExactlyInAnyOrder("公開", "非公開", "非公開の自己記録");
    }

    @Test
    @DisplayName("スケジュール・活動記録の成績: 管理者には全指標、記録の本人には公開の指標だけ、他の正式メンバーには何も出さず、サポーターは 403")
    void scheduleAndActivityPerformance() throws Exception {
        for (String path : List.of(TEAM + "/schedules/" + SCHEDULE_ID + "/performance",
                TEAM + "/activities/" + ACTIVITY_ID + "/performance")) {
            assertThat(names(call(fx.admin, path), "$.data..metricName"))
                    .containsExactlyInAnyOrder("公開", "非公開", "非公開の自己記録");
            assertThat(names(call(fx.member, path), "$.data..metricName")).as(path).containsExactly("公開");
            for (Long viewer : List.of(fx.otherMember, fx.systemAdminMember)) {
                assertThat(names(call(viewer, path), "$.data..metricName")).as("%s viewer=%s", path, viewer).isEmpty();
            }
            assertForbidden(fx.supporter, path);
        }
    }

    @Test
    @DisplayName("CSV: 管理者には全指標、管理者以外は 403（公開・非公開のどの指標を指定しても同じ）")
    void export_rows() throws Exception {
        String path = TEAM + "/performance/records/export";
        assertThat(call(fx.admin, path).lines()).hasSize(4);
        assertThat(call(fx.admin, path + "?metricId=" + hidden)).contains("非公開");
        for (Long viewer : nonAdmins()) {
            assertForbidden(viewer, path);
            for (Long metricId : List.of(visible, hidden, hiddenSelfRecordable)) {
                assertForbidden(viewer, path + "?metricId=" + metricId);
            }
        }
    }

    @Test
    @DisplayName("CSV の件数: 1,000 件を超えると管理者は 202、管理者以外は 202 にも CSV にもならず 403（自分の記録に絞っても同じ）")
    void export_overLimitIsForbiddenToo() throws Exception {
        recordRepository.saveAllAndFlush(IntStream.range(0, 1_000).mapToObj(i -> record(hidden)).toList());
        em.clear();
        String path = TEAM + "/performance/records/export?metricId=" + hidden;
        assertThat(status(fx.admin, path)).isEqualTo(202);
        for (Long viewer : nonAdmins()) {
            assertForbidden(viewer, path);
            assertForbidden(viewer, path + "&userId=" + viewer);
        }
    }

    @Test
    @DisplayName("指標定義の一覧: 正式メンバーには非公開の指標を返さない。ただし自己記録できる指標は入力に要るので返す。サポーターは 403")
    void metricDefinitions() throws Exception {
        String path = TEAM + "/performance/metrics";
        assertThat(names(call(fx.admin, path), "$.data[*].definition.name"))
                .containsExactlyInAnyOrder("公開", "非公開", "非公開の自己記録");
        for (Long viewer : List.of(fx.member, fx.otherMember, fx.systemAdminMember)) {
            assertThat(names(call(viewer, path), "$.data[*].definition.name")).as("viewer=%s", viewer)
                    .containsExactlyInAnyOrder("公開", "非公開の自己記録");
        }
        assertForbidden(fx.supporter, path);
    }

    private List<Long> nonAdmins() {
        return List.of(fx.member, fx.otherMember, fx.supporter, fx.systemAdminMember);
    }

    private Long metric(String name, boolean visibleToMembers, boolean selfRecordable) {
        return metricRepository.saveAndFlush(PerformanceMetricEntity.builder().teamId(fx.teamA).name(name).unit("km")
                .dataType(MetricDataType.DECIMAL).aggregationType(AggregationType.SUM)
                .isVisibleToMembers(visibleToMembers).isSelfRecordable(selfRecordable).build()).getId();
    }

    private PerformanceRecordEntity record(Long metricId) {
        return PerformanceRecordEntity.builder().metricId(metricId).userId(fx.member)
                .scheduleId(SCHEDULE_ID).activityResultId(ACTIVITY_ID)
                .recordedDate(LocalDate.now().minusDays(1)).value(BigDecimal.TEN)
                .source(RecordSource.ADMIN).recordedBy(fx.admin).build();
    }

    private int status(Long actor, String path) throws Exception {
        return mockMvc.perform(get(path, fx.teamA).with(user(actor.toString()))).andReturn().getResponse().getStatus();
    }

    private void assertForbidden(Long actor, String path) throws Exception {
        var response = mockMvc.perform(get(path, fx.teamA).with(user(actor.toString()))).andReturn().getResponse();
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as("%s actor=%s %s", path, actor, body).isEqualTo(403);
        assertThat((String) JsonPath.read(body, "$.error.code")).isEqualTo("COMMON_002");
    }

    private String call(Long actor, String path) throws Exception {
        var response = mockMvc.perform(get(path, fx.teamA).with(user(actor.toString()))).andReturn().getResponse();
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as("%s actor=%s %s", path, actor, body).isEqualTo(200);
        return body;
    }

    private static List<String> names(String body, String path) {
        return JsonPath.read(body, path);
    }
}
