package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Arrays;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 範囲外 ScopeType の裏口閉鎖（陣 A3-5）の実 HTTP 統合試験。
 *
 * <ul>
 *   <li>(AC1) 閉鎖中、範囲内の汎用 API に範囲外のスコープ種別（村・大会・ディビジョン・委員会）を渡すと、
 *       パス変数・クエリ・ボディのどれで渡しても、権限あり／なし／他テナントを問わず 403 {@code FEATURE_GATE_001}。</li>
 *   <li>(AC2) 閉鎖中でも範囲内スコープ（TEAM）は従来どおり（所属者 200、非所属・他テナントは業務の 403 で
 *       {@code FEATURE_GATE_001} ではない）。</li>
 *   <li>(AC3) 開放中（テスト既定）は範囲外スコープ指定でも閉鎖コードを返さない（従来どおりの業務応答）。</li>
 *   <li>(AC4) 閉鎖中の {@code GET /timeline/my} は 200（範囲外の村投稿の除外は {@code TimelinePostServiceTest}）。</li>
 * </ul>
 */
@DisplayName("範囲外 ScopeType の裏口閉鎖（陣 A3-5）実 HTTP 統合試験")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ExtendedScopeTypeBackdoorIT extends AbstractMySqlIntegrationTest {

    private static final String GATE_CODE = "FEATURE_GATE_001";

    private static final long SCOPE_ADMIN_ID = 926_120_601L;
    private static final long SCOPE_MEMBER_ID = 926_120_602L;
    private static final long OUTSIDER_ID = 926_120_603L;
    private static final long OTHER_TENANT_ADMIN_ID = 926_120_604L;

    private static final String FIXTURE_SLUG_PREFIX = "a35bd-";
    private static final String VILLAGE_UUID = "0192e3a0-0000-7000-8000-000000000001";

    private static Fixture fixture;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @PersistenceContext
    private EntityManager em;

    @BeforeEach
    void ensureFixture() {
        if (fixture != null && rowExists(fixture.teamId())) {
            return;
        }
        fixture = new TransactionTemplate(transactionManager).execute(tx -> createFixture());
    }

    @AfterAll
    static void cleanupFixture(@Autowired JdbcTemplate jdbc) {
        String userIds = Arrays.stream(Persona.values())
                .map(p -> Long.toString(p.userId))
                .reduce((a, b) -> a + "," + b)
                .orElseThrow();
        jdbc.update("DELETE FROM user_roles WHERE user_id IN (" + userIds + ")");
        jdbc.update("DELETE FROM memberships WHERE user_id IN (" + userIds + ")");
        jdbc.update("DELETE FROM users WHERE id IN (" + userIds + ")");
        jdbc.update("DELETE FROM teams WHERE slug LIKE '" + FIXTURE_SLUG_PREFIX + "%'");
        jdbc.update("DELETE FROM organizations WHERE slug LIKE '" + FIXTURE_SLUG_PREFIX + "%'");
        fixture = null;
    }

    // =====================================================================
    // AC1: 閉鎖中は範囲外スコープ指定が 403 FEATURE_GATE_001（三様）
    // =====================================================================

    @ParameterizedTest(name = "{0} × {1}")
    @MethodSource("backdoorCases")
    @ExtendedScopeClosed
    @DisplayName("(AC1) 閉鎖中は範囲外スコープ指定が、権限あり・なし・他テナントのいずれでも403 FEATURE_GATE_001")
    void 閉鎖中の範囲外スコープ指定は403(Backdoor endpoint, Persona persona) throws Exception {
        mockMvc.perform(build(endpoint).with(as(persona)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value(GATE_CODE));
    }

    static Stream<Arguments> backdoorCases() {
        return Arrays.stream(Backdoor.values())
                .flatMap(e -> Stream.of(Persona.values()).map(p -> Arguments.of(e, p)));
    }

    // =====================================================================
    // AC2: 閉鎖中でも範囲内スコープは従来どおり
    // =====================================================================

    @ParameterizedTest(name = "{0}")
    @EnumSource(InScope.class)
    @ExtendedScopeClosed
    @DisplayName("(AC2) 閉鎖中でも範囲内スコープ（TEAM）は所属者に従来どおり200、非所属・他テナントは業務の拒否（閉鎖コードではない）")
    void 閉鎖中でも範囲内スコープは従来どおり(InScope endpoint) throws Exception {
        MvcResult member = mockMvc.perform(buildIn(endpoint).with(as(Persona.SCOPE_MEMBER))).andReturn();
        assertThat(member.getResponse().getStatus()).as("所属者 %s", endpoint).isEqualTo(200);

        for (Persona denied : new Persona[]{Persona.OUTSIDER, Persona.OTHER_TENANT_ADMIN}) {
            MvcResult result = mockMvc.perform(buildIn(endpoint).with(as(denied))).andReturn();
            assertThat(result.getResponse().getContentAsString())
                    .as("%s × %s は閉鎖コードではなく業務の拒否", endpoint, denied)
                    .doesNotContain(GATE_CODE);
            assertThat(result.getResponse().getStatus()).as("%s × %s", endpoint, denied).isEqualTo(403);
        }
    }

    // =====================================================================
    // AC3: 開放中（テスト既定）は従来どおり（閉鎖コードを返さない）
    // =====================================================================

    @ParameterizedTest(name = "{0}")
    @EnumSource(Backdoor.class)
    @DisplayName("(AC3) 開放中は範囲外スコープ指定でも閉鎖コード FEATURE_GATE_001 を返さない（従来どおり）")
    void 開放中は従来どおり(Backdoor endpoint) throws Exception {
        MvcResult result = mockMvc.perform(build(endpoint).with(as(Persona.SCOPE_ADMIN))).andReturn();
        assertThat(result.getResponse().getContentAsString()).as("%s", endpoint).doesNotContain(GATE_CODE);
    }

    // =====================================================================
    // AC4: 閉鎖中の /timeline/my は成功する（村投稿の除外は単体試験）
    // =====================================================================

    @Test
    @ExtendedScopeClosed
    @DisplayName("(AC4) 閉鎖中でも GET /timeline/my は200（範囲外の村を集約から外すだけで落ちない）")
    void 閉鎖中のマイタイムラインは200() throws Exception {
        mockMvc.perform(request(HttpMethod.GET, "/api/v1/timeline/my").with(as(Persona.SCOPE_MEMBER)))
                .andExpect(status().isOk());
    }

    // =====================================================================
    // 定義
    // =====================================================================

    /** 範囲内の汎用 API に範囲外スコープ種別を渡す入口（パス変数・クエリ・ボディ）。 */
    enum Backdoor {
        PATH_VILLAGES_BULLETIN(HttpMethod.GET, "/api/v1/villages/{team}/bulletin/threads", null),
        PATH_TOURNAMENTS_BULLETIN(HttpMethod.GET, "/api/v1/tournaments/{team}/bulletin/threads", null),
        PATH_COMMITTEES_BULLETIN(HttpMethod.GET, "/api/v1/committees/{team}/bulletin/categories", null),
        PATH_VILLAGES_SURVEYS(HttpMethod.GET, "/api/v1/villages/{team}/surveys", null),
        QUERY_TIMELINE_VILLAGE(HttpMethod.GET, "/api/v1/timeline/feed?scopeType=VILLAGE&scopeVillageId=" + VILLAGE_UUID, null),
        QUERY_TIMELINE_VILLAGE_LOWER(HttpMethod.GET, "/api/v1/timeline?scopeType=village&scopeVillageId=" + VILLAGE_UUID, null),
        QUERY_GLOBAL_BULLETIN_VILLAGE(HttpMethod.GET,
                "/api/v1/bulletin/threads?scope_type=VILLAGE&scope_id=0&scope_village_id=" + VILLAGE_UUID, null),
        QUERY_GLOBAL_BULLETIN_TOURNAMENT(HttpMethod.GET, "/api/v1/bulletin/threads?scope_type=TOURNAMENT&scope_id=1", null),
        QUERY_ACTIVITIES_COMMITTEE(HttpMethod.GET, "/api/v1/activities?scope_type=COMMITTEE&scope_id={team}", null),
        QUERY_ACTIVITY_TEMPLATES_COMMITTEE(HttpMethod.GET,
                "/api/v1/activity-templates?scope_type=COMMITTEE&scope_id={team}", null),
        BODY_TIMELINE_POST_VILLAGE(HttpMethod.POST, "/api/v1/timeline/posts",
                "{\"content\":\"x\",\"scopeType\":\"VILLAGE\",\"scopeId\":\"0\",\"scopeVillageId\":\"" + VILLAGE_UUID + "\"}"),
        BODY_BULLETIN_READ_ALL_VILLAGE(HttpMethod.POST, "/api/v1/bulletin/threads/read-all",
                "{\"scopeType\":\"VILLAGE\",\"scopeId\":0,\"scopeVillageId\":\"" + VILLAGE_UUID + "\"}"),
        BODY_BULLETIN_CREATE_TOURNAMENT(HttpMethod.POST, "/api/v1/bulletin/threads",
                "{\"scopeType\":\"TOURNAMENT\",\"scopeId\":1,\"title\":\"t\",\"body\":\"b\"}");

        final HttpMethod method;
        final String path;
        final String body;

        Backdoor(HttpMethod method, String path, String body) {
            this.method = method;
            this.path = path;
            this.body = body;
        }
    }

    /** 範囲内スコープ（TEAM）の同種 API。 */
    enum InScope {
        BULLETIN_THREADS("/api/v1/teams/{team}/bulletin/threads"),
        BULLETIN_CATEGORIES("/api/v1/teams/{team}/bulletin/categories"),
        TIMELINE_FEED("/api/v1/timeline/feed?scopeType=TEAM&scopeId={team}"),
        ACTIVITIES("/api/v1/activities?scope_type=TEAM&scope_id={team}");

        final String path;

        InScope(String path) {
            this.path = path;
        }
    }

    enum Persona {
        SCOPE_ADMIN(SCOPE_ADMIN_ID),
        SCOPE_MEMBER(SCOPE_MEMBER_ID),
        OUTSIDER(OUTSIDER_ID),
        OTHER_TENANT_ADMIN(OTHER_TENANT_ADMIN_ID);

        final long userId;

        Persona(long userId) {
            this.userId = userId;
        }
    }

    // =====================================================================
    // 補助
    // =====================================================================

    private record Fixture(Long teamId, Long orgId) {
    }

    private Fixture createFixture() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        Long teamId = TeamOrgFixtureHelper.insertTeam(em, "A3-5 対象チーム", FIXTURE_SLUG_PREFIX + "team-" + suffix);
        Long orgId = TeamOrgFixtureHelper.insertOrganization(em, "A3-5 対象組織", FIXTURE_SLUG_PREFIX + "org-" + suffix);
        Long otherTeamId = TeamOrgFixtureHelper.insertTeam(em, "A3-5 他テナントチーム",
                FIXTURE_SLUG_PREFIX + "other-team-" + suffix);
        Long otherOrgId = TeamOrgFixtureHelper.insertOrganization(em, "A3-5 他テナント組織",
                FIXTURE_SLUG_PREFIX + "other-org-" + suffix);
        for (long id : new long[]{SCOPE_ADMIN_ID, SCOPE_MEMBER_ID, OUTSIDER_ID, OTHER_TENANT_ADMIN_ID}) {
            MembershipTestHelper.insertActiveUser(em, id);
        }
        insertAdmin(SCOPE_ADMIN_ID, teamId, orgId);
        MembershipTestHelper.insertMembership(em, SCOPE_MEMBER_ID, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        insertAdmin(OTHER_TENANT_ADMIN_ID, otherTeamId, otherOrgId);
        return new Fixture(teamId, orgId);
    }

    private void insertAdmin(long userId, Long teamId, Long orgId) {
        MembershipTestHelper.insertMembership(em, userId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, userId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, userId, "ADMIN", teamId, null);
        MembershipTestHelper.insertUserRole(em, userId, "ADMIN", null, orgId);
    }

    private boolean rowExists(Long teamId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM teams WHERE id = ?", Integer.class, teamId);
        return n != null && n > 0;
    }

    private static RequestPostProcessor as(Persona persona) {
        return user(Long.toString(persona.userId)).roles("USER");
    }

    private static MockHttpServletRequestBuilder build(Backdoor e) {
        return builder(e.method, e.path, e.body);
    }

    private static MockHttpServletRequestBuilder buildIn(InScope e) {
        return builder(HttpMethod.GET, e.path, null);
    }

    private static MockHttpServletRequestBuilder builder(HttpMethod method, String template, String body) {
        MockHttpServletRequestBuilder b = request(method, template.replace("{team}", String.valueOf(fixture.teamId())));
        if (body != null) {
            b = b.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return b;
    }
}
