package com.mannschaft.app.performance;

import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.performance.entity.PerformanceMetricEntity;
import com.mannschaft.app.performance.entity.PerformanceRecordEntity;
import com.mannschaft.app.performance.repository.PerformanceMetricRepository;
import com.mannschaft.app.performance.repository.PerformanceRecordRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamScopeFixture;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * F07.2 パフォーマンスの閲覧範囲（CMP-261224-1926・2026-12-26 御裁可。実 Security・実 MySQL）。
 *
 * <p>管理者（ADMIN / DEPUTY_ADMIN）は全員の成績を見られる。正式メンバーが見られるのは自分の成績だけ
 * （チーム統計のランキングを除く）。サポーターと部外者はチーム配下の API を一切使えない。SYSTEM_ADMIN は特別扱いしない。</p>
 *
 * <p>記録は {@code member} / {@code otherMember} / {@code systemAdminMember} / {@code supporter} に、公開・非公開の指標で
 * 1 件ずつ。値と記録日は人ごとに違うので、本文に他人の値・記録日・利用者 ID が混ざれば検出できる。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("F07.2 パフォーマンスの閲覧範囲（自分の成績だけ・管理者は全員・サポーターは不可）")
class PerformanceViewerScopeIT extends AbstractMySqlIntegrationTest {

    private static final Long SCHEDULE_ID = 930_001L;
    private static final Long ACTIVITY_ID = 940_001L;
    private static final Long MISSING_USER_ID = 9_999_999_999L;

    private static final String TEAM = "/api/v1/teams/{teamId}";
    private static final String METRICS = TEAM + "/performance/metrics";
    private static final String LINKABLE_FIELDS = METRICS + "/linkable-fields";
    private static final String STATS = TEAM + "/performance/stats";
    private static final String EXPORT = TEAM + "/performance/records/export";
    private static final String SELF_RECORD = TEAM + "/performance/records/self";
    /** {@code {viewer}} は閲覧者自身の利用者 ID に置き換える。 */
    private static final String OWN_PERFORMANCE = TEAM + "/members/{viewer}/performance";
    private static final String SCHEDULE = TEAM + "/schedules/930001/performance";
    private static final String ACTIVITY = TEAM + "/activities/940001/performance";

    @Autowired private MockMvc mockMvc;
    @Autowired private PerformanceMetricRepository metricRepository;
    @Autowired private PerformanceRecordRepository recordRepository;
    @PersistenceContext private EntityManager em;

    /** 記録を持つ 1 人分の、本文に出たら本人のものと分かる値。 */
    private record Owner(Long userId, String visibleValue, String hiddenValue, LocalDate recordedDate) {
    }

    private TeamScopeFixture fx;
    private Long deputy;
    private Long visible;
    private Long hidden;
    private Owner member;
    private Owner otherMember;
    private Owner systemAdminMember;
    private Owner supporter;

    @BeforeEach
    void setUp() {
        fx = new TeamScopeFixture(em, null);
        deputy = fx.insertUser("副管理", "六郎");
        fx.join(deputy, fx.teamA, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, deputy, "DEPUTY_ADMIN", fx.teamA, null);
        visible = metric("公開", true);
        hidden = metric("非公開", false);
        member = owner(fx.member, "1111.25", "2222.25", 2);
        otherMember = owner(fx.otherMember, "3333.25", "4444.25", 3);
        systemAdminMember = owner(fx.systemAdminMember, "5555.25", "6666.25", 4);
        supporter = owner(fx.supporter, "7777.25", "8888.25", 5);
        em.flush();
        em.clear();
    }

    // ── AC-1・AC-2 メンバー別成績 ──────────────────────────────────

    @Test
    @DisplayName("AC-1: 管理者（ADMIN・DEPUTY_ADMIN）は他人のメンバー別成績を、非公開の指標まで見られる")
    void memberPerformance_adminsSeeEveryone() throws Exception {
        for (Long admin : List.of(fx.admin, deputy)) {
            for (Owner owner : List.of(member, otherMember, systemAdminMember)) {
                String body = ok(admin, performanceOf(owner.userId()));
                assertThat(strings(body, "$.data.metrics[*].name")).containsExactlyInAnyOrder("公開", "非公開");
                assertThat(body).as("viewer=%s", admin).contains(owner.visibleValue(), owner.hiddenValue());
            }
        }
    }

    @Test
    @DisplayName("AC-1・AC-6: 正式メンバー（在籍する SYSTEM_ADMIN を含む）は自分の成績を、非公開の指標まで見られる")
    void memberPerformance_membersSeeOwn() throws Exception {
        for (Owner viewer : regularMembers()) {
            String body = ok(viewer.userId(), OWN_PERFORMANCE);
            assertThat(strings(body, "$.data.metrics[*].name")).containsExactlyInAnyOrder("公開", "非公開");
            assertThat(body).contains(viewer.visibleValue(), viewer.hiddenValue());
            assertNothingOfOthers(body, viewer);
        }
    }

    @Test
    @DisplayName("AC-1・AC-2・AC-6: 正式メンバーが他人を指定すると 403 COMMON_002。対象者の在籍・存在で応答が変わらない")
    void memberPerformance_othersAreForbiddenUniformly() throws Exception {
        for (Owner viewer : regularMembers()) {
            Owner colleague = viewer.equals(member) ? otherMember : member;
            String colleagueError = forbidden(get(performanceOf(colleague.userId()), fx.teamA), viewer.userId());
            for (Long target : List.of(fx.admin, fx.supporter, fx.teamBAdmin, MISSING_USER_ID)) {
                assertThat(forbidden(get(performanceOf(target), fx.teamA), viewer.userId()))
                        .as("viewer=%s target=%s", viewer, target).isEqualTo(colleagueError);
            }
        }
    }

    // ── AC-3 CSV ──────────────────────────────────────────────

    @Test
    @DisplayName("AC-3: CSV は管理者（ADMIN・DEPUTY_ADMIN）には全員・全指標を返す")
    void export_admins() throws Exception {
        for (Long admin : List.of(fx.admin, deputy)) {
            String csv = ok(admin, EXPORT);
            assertThat(csv.lines()).as("見出しと 4 人 × 2 指標").hasSize(9);
            for (Owner owner : List.of(member, otherMember, systemAdminMember, supporter)) {
                assertThat(csv).contains(owner.visibleValue(), owner.hiddenValue());
            }
        }
    }

    @Test
    @DisplayName("AC-3・AC-6: CSV は正式メンバーには 403（自分の userId・非公開の metricId・その両方を指定しても同じ）")
    void export_membersAreForbidden() throws Exception {
        for (Owner viewer : regularMembers()) {
            String self = "userId=" + viewer.userId();
            for (String query : List.of("", "?" + self, "?metricId=" + visible, "?metricId=" + hidden,
                    "?metricId=" + hidden + "&" + self)) {
                forbidden(get(EXPORT + query, fx.teamA), viewer.userId());
            }
        }
    }

    // ── AC-4 予定別・活動別 ─────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {SCHEDULE, ACTIVITY})
    @DisplayName("AC-4: 予定別・活動別は、管理者（ADMIN・DEPUTY_ADMIN）には全員・全指標を返す")
    void linkedPerformance_admins(String path) throws Exception {
        for (Long admin : List.of(fx.admin, deputy)) {
            String body = ok(admin, path);
            assertThat(longs(body, "$.data.members[*].userId")).containsExactlyInAnyOrder(
                    fx.member, fx.otherMember, fx.systemAdminMember, fx.supporter);
            for (Owner owner : List.of(member, otherMember, systemAdminMember, supporter)) {
                assertThat(body).contains(owner.visibleValue(), owner.hiddenValue());
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {SCHEDULE, ACTIVITY})
    @DisplayName("AC-4・AC-6: 予定別・活動別は、正式メンバーには公開の指標の自分の記録だけを返す（他人の ID・名前・値・記録日は出ない）")
    void linkedPerformance_membersSeeOwnVisible(String path) throws Exception {
        for (Owner viewer : regularMembers()) {
            String body = ok(viewer.userId(), path);
            assertThat(longs(body, "$.data.members[*].userId")).as("viewer=%s", viewer).containsExactly(viewer.userId());
            assertThat(strings(body, "$.data.members[*].records[*].metricName")).containsExactly("公開");
            assertThat(body).contains(viewer.visibleValue()).doesNotContain(viewer.hiddenValue());
            assertThat((String) JsonPath.read(body, "$.data.recordedDate")).isEqualTo(viewer.recordedDate().toString());
            assertNothingOfOthers(body, viewer);
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {SCHEDULE, ACTIVITY})
    @DisplayName("AC-4: 見せられる自分の記録が無い正式メンバーには、200 で members は空・recordedDate は null（他人の記録日を出さない）")
    void linkedPerformance_withoutOwnRecord(String path) throws Exception {
        Long noRecord = fx.insertUser("記録", "無子");
        fx.join(noRecord, fx.teamA, RoleKind.MEMBER);
        Long hiddenOnly = fx.insertUser("非公開", "のみ子");
        fx.join(hiddenOnly, fx.teamA, RoleKind.MEMBER);
        record(hidden, hiddenOnly, "9999.25", LocalDate.now().minusDays(6));
        em.clear();
        for (Long viewer : List.of(noRecord, hiddenOnly)) {
            String body = ok(viewer, path);
            assertThat(longs(body, "$.data.members[*].userId")).as("viewer=%s", viewer).isEmpty();
            assertThat((Object) JsonPath.read(body, "$.data.recordedDate")).as("viewer=%s", viewer).isNull();
            assertThat(body).doesNotContain("9999.25");
            for (Owner owner : List.of(member, otherMember, systemAdminMember, supporter)) {
                assertNothingOf(body, owner);
            }
        }
    }

    // ── AC-5 サポーター ────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {METRICS, LINKABLE_FIELDS, STATS, OWN_PERFORMANCE, EXPORT, SCHEDULE, ACTIVITY})
    @DisplayName("AC-5: サポーターは、公開側のチームでも、自分の記録があっても、チーム配下の閲覧 API が 403 COMMON_002")
    void supporter_readsAreForbidden(String path) throws Exception {
        forbidden(get(forViewer(path, fx.supporter), fx.teamA), fx.supporter);
    }

    @Test
    @DisplayName("AC-5: サポーターの自己記録は 403 COMMON_002 で、記録は 1 件も増えない（指標の有無でも応答が変わらない）")
    void supporter_selfRecordIsForbidden() throws Exception {
        long before = recordRepository.count();
        String error = forbidden(selfRecord(visible), fx.supporter);
        assertThat(recordRepository.count()).isEqualTo(before);
        assertThat(forbidden(selfRecord(999_999_999L), fx.supporter)).isEqualTo(error);
    }

    // ── AC-6・AC-7 部外者 ───────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {METRICS, LINKABLE_FIELDS, STATS, OWN_PERFORMANCE, EXPORT, SCHEDULE, ACTIVITY})
    @DisplayName("AC-6・AC-7: 他チームの ADMIN と、在籍しない SYSTEM_ADMIN は同じ 403 COMMON_002")
    void outsiders_readsAreForbidden(String path) throws Exception {
        String error = forbidden(get(forViewer(path, fx.teamBAdmin), fx.teamA), fx.teamBAdmin);
        assertThat(forbidden(get(forViewer(path, fx.systemAdmin), fx.teamA), fx.systemAdmin)).isEqualTo(error);
    }

    @Test
    @DisplayName("AC-6・AC-7: 他チームの ADMIN と、在籍しない SYSTEM_ADMIN の自己記録は同じ 403 で、記録は増えない")
    void outsiders_selfRecordIsForbidden() throws Exception {
        long before = recordRepository.count();
        String error = forbidden(selfRecord(visible), fx.teamBAdmin);
        assertThat(forbidden(selfRecord(visible), fx.systemAdmin)).isEqualTo(error);
        assertThat(recordRepository.count()).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-7: 公開側のチームを退会し ADMIN・DEPUTY_ADMIN のロールだけが残った人は、閲覧も自己記録も部外者と同じ 403")
    void formerAdminsWithRemainingRole_areForbidden() throws Exception {
        String outsiderError = forbidden(get(STATS, fx.teamA), fx.teamBAdmin);
        for (Long former : List.of(fx.admin, deputy)) {
            assertThat(ok(former, EXPORT)).as("退会前は管理者として見られる").contains(member.visibleValue());
            fx.leave(former, fx.teamA);
            em.flush();
            em.clear();
            for (String path : List.of(METRICS, LINKABLE_FIELDS, STATS, OWN_PERFORMANCE, performanceOf(fx.member),
                    EXPORT, SCHEDULE, ACTIVITY)) {
                assertThat(forbidden(get(forViewer(path, former), fx.teamA), former)).as(path).isEqualTo(outsiderError);
            }
            long before = recordRepository.count();
            assertThat(forbidden(selfRecord(visible), former)).isEqualTo(outsiderError);
            assertThat(recordRepository.count()).isEqualTo(before);
        }
    }

    // ── AC-8 変えないもの ───────────────────────────────────────

    @Test
    @DisplayName("AC-8・AC-6: チーム統計は、正式メンバーに公開の指標とチーム全員のランキングを返す")
    void stats_unchangedForMembers() throws Exception {
        for (Owner viewer : regularMembers()) {
            String body = ok(viewer.userId(), STATS);
            assertThat(strings(body, "$.data.metrics[*].name")).as("viewer=%s", viewer).containsExactly("公開");
            assertThat(longs(body, "$.data.metrics[0].ranking[*].userId")).containsExactlyInAnyOrder(
                    fx.member, fx.otherMember, fx.systemAdminMember, fx.supporter);
        }
    }

    @Test
    @DisplayName("AC-8・AC-6: 指標一覧・連携可能フィールドは正式メンバーに 200、自己記録は 201 で本人の記録が 1 件増える")
    void metricsAndSelfRecord_unchangedForMembers() throws Exception {
        for (Owner viewer : regularMembers()) {
            assertThat(strings(ok(viewer.userId(), METRICS), "$.data[*].definition.name")).contains("公開");
            ok(viewer.userId(), LINKABLE_FIELDS);
            long before = recordRepository.count();
            MockHttpServletResponse created = call(selfRecord(visible), viewer.userId());
            assertThat(created.getStatus()).as(text(created)).isEqualTo(201);
            assertThat(((Number) JsonPath.read(text(created), "$.data.actor.userId")).longValue()).isEqualTo(viewer.userId());
            assertThat(recordRepository.count()).isEqualTo(before + 1);
        }
    }

    @Test
    @DisplayName("AC-8・AC-5: 自分の成績（/performance/me）は、正式メンバーにもサポーターにも本人の全指標を従来どおり返す")
    void myPerformance_unchanged() throws Exception {
        for (Owner viewer : List.of(member, otherMember, systemAdminMember, supporter)) {
            String body = ok(viewer.userId(), "/api/v1/performance/me?teamId={teamId}");
            assertThat(strings(body, "$.data[0].metrics[*].name")).as("viewer=%s", viewer)
                    .containsExactlyInAnyOrder("公開", "非公開");
            assertThat(body).contains(viewer.visibleValue(), viewer.hiddenValue());
            assertNothingOfOthers(body, viewer);
        }
    }

    // ── 補助 ────────────────────────────────────────────────

    /** 管理ロールを持たない正式メンバー（在籍する SYSTEM_ADMIN も一般メンバーと同じ）。 */
    private List<Owner> regularMembers() {
        return List.of(member, otherMember, systemAdminMember);
    }

    private void assertNothingOfOthers(String body, Owner viewer) {
        for (Owner owner : List.of(member, otherMember, systemAdminMember, supporter)) {
            if (!owner.equals(viewer)) {
                assertNothingOf(body, owner);
            }
        }
    }

    private static void assertNothingOf(String body, Owner owner) {
        assertThat(body).doesNotContain(owner.visibleValue(), owner.hiddenValue());
        assertThat(longs(body, "$..userId")).doesNotContain(owner.userId());
        assertThat(strings(body, "$..displayName")).doesNotContain("User#" + owner.userId());
        assertThat(strings(body, "$..recordedDate")).doesNotContain(owner.recordedDate().toString());
    }

    private Long metric(String name, boolean visibleToMembers) {
        return metricRepository.saveAndFlush(PerformanceMetricEntity.builder().teamId(fx.teamA).name(name).unit("km")
                .dataType(MetricDataType.DECIMAL).aggregationType(AggregationType.SUM)
                .isVisibleToMembers(visibleToMembers).isSelfRecordable(visibleToMembers).build()).getId();
    }

    private Owner owner(Long userId, String visibleValue, String hiddenValue, int daysAgo) {
        LocalDate date = LocalDate.now().minusDays(daysAgo);
        record(visible, userId, visibleValue, date);
        record(hidden, userId, hiddenValue, date);
        return new Owner(userId, visibleValue, hiddenValue, date);
    }

    private void record(Long metricId, Long userId, String value, LocalDate date) {
        recordRepository.saveAndFlush(PerformanceRecordEntity.builder().metricId(metricId).userId(userId)
                .scheduleId(SCHEDULE_ID).activityResultId(ACTIVITY_ID)
                .recordedDate(date).value(new BigDecimal(value))
                .source(RecordSource.ADMIN).recordedBy(fx.admin).build());
    }

    private static String performanceOf(Long userId) {
        return forViewer(OWN_PERFORMANCE, userId);
    }

    private static String forViewer(String path, Long viewer) {
        return path.replace("{viewer}", viewer.toString());
    }

    private MockHttpServletRequestBuilder selfRecord(Long metricId) {
        return post(SELF_RECORD, fx.teamA).contentType(MediaType.APPLICATION_JSON)
                .content("{\"metricId\":%d,\"recordedDate\":\"%s\",\"value\":1.5}".formatted(metricId, LocalDate.now()));
    }

    private MockHttpServletResponse call(MockHttpServletRequestBuilder request, Long actor) throws Exception {
        return mockMvc.perform(request.with(user(actor.toString()))).andReturn().getResponse();
    }

    private String ok(Long actor, String path) throws Exception {
        MockHttpServletResponse response = call(get(forViewer(path, actor), fx.teamA), actor);
        assertThat(response.getStatus()).as("%s actor=%s %s", path, actor, text(response)).isEqualTo(200);
        return text(response);
    }

    /** 403 COMMON_002 であることを確かめ、応答の本文（同じ拒否かの比較用）を返す。 */
    private String forbidden(MockHttpServletRequestBuilder request, Long actor) throws Exception {
        MockHttpServletResponse response = call(request, actor);
        String body = text(response);
        assertThat(response.getStatus()).as("actor=%s %s", actor, body).isEqualTo(403);
        assertThat((String) JsonPath.read(body, "$.error.code")).isEqualTo("COMMON_002");
        assertThat(response.getHeader("Content-Disposition")).as("CSV として返さない").isNull();
        return body;
    }

    private static String text(MockHttpServletResponse response) throws Exception {
        return response.getContentAsString(StandardCharsets.UTF_8);
    }

    private static List<String> strings(String body, String path) {
        return JsonPath.read(body, path);
    }

    private static List<Long> longs(String body, String path) {
        List<Number> values = JsonPath.read(body, path);
        return values.stream().map(Number::longValue).toList();
    }
}
