package com.mannschaft.app.team.affiliation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261020-1559 AC-A8: {@code {teamSlug}} を持つチーム側の加盟 API 8本は、slug でも数値 ID でも
 * 同じ認可・越境の応答になる。
 *
 * <p>OpenAPI の型を {@code string} に直すだけで実行時の挙動は変えないため、本クラスは現行の契約を固定する
 * characterization test である（修正の前から green）。拒否が副作用を残さないことは、コミットする方式で
 * 行・制限・通知の outbox・監査を読んで確かめ、同じ読み方が成功時には増えることを陽性対照にする。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261020-1559 AC-A8: チーム側の加盟 API の slug／数値 ID 両対応の認可契約")
class TeamScopeSlugOrIdContractIT extends TeamOrgInviteItSupport {

    private static final long MISSING_ID = 987_654_321L;

    /**
     * SYSTEM_ADMIN として送る主体。本番の {@code JwtAuthenticationFilter} は access token の roles
     * （SYSTEM_ADMIN は {@code ["MEMBER", "SYSTEM_ADMIN"]}）に {@code ROLE_} を付けた権限を与えるので、
     * {@link #expect} も同じ権限を付ける。
     */
    private final Set<Long> systemAdminActors = new HashSet<>();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void seed() {
        inTx(() -> {
            seedAffiliationPermission();
            return null;
        });
    }

    @AfterEach
    void cleanUp() {
        deleteCommittedFixtures(jdbc);
    }

    // =====================================================================
    // 成功
    // =====================================================================

    @ParameterizedTest(name = "{0} / {1}")
    @CsvSource({"ADMIN,SLUG", "ADMIN,ID", "GRANTED_MEMBER,SLUG", "GRANTED_MEMBER,ID"})
    @DisplayName("成功: チーム ADMIN と付与された MEMBER は8本すべてを実行できる")
    void 加盟操作者は8本すべて成功する(String actorKind, String keyKind) throws Exception {
        TeamFx team = inTx(this::newTeam);
        long actor = inTx(() -> {
            long u = newUser();
            if (actorKind.equals("ADMIN")) {
                makeTeamAdmin(u, team.id());
            } else {
                makeTeamMember(u, team.id());
                grantAffiliationByPermissionGroup(u, team.id(), "MEMBER");
            }
            return u;
        });
        String key = key(team, keyKind);
        OrgFx applied = inTx(this::newOrg);
        OrgFx accepted = inTx(this::newOrg);
        OrgFx declined = inTx(this::newOrg);

        MvcResult created = expect(actor, applyRequest(key, applied), 201);
        long applicationId = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("id").asLong();
        assertSameList(actor, team, "org-applications", String.valueOf(applicationId));
        expect(actor, delete("/api/v1/teams/{team}/org-applications/{id}", key, applicationId), 204);
        assertThat(count("team_org_memberships", team.id())).isZero();

        long acceptId = inTx(() -> invite(team, accepted));
        long declineId = inTx(() -> invite(team, declined));
        assertSameList(actor, team, "org-invites", String.valueOf(acceptId), String.valueOf(declineId));
        expect(actor, post("/api/v1/teams/{team}/org-invites/{id}/accept", key, acceptId), 200);
        expect(actor, rejectRequest(key, declineId), 200);
        UUID restrictionId = inTx(() -> restrictionIdOf(declined.id(), team.id(), "ORG_INVITE"));
        assertSameList(actor, team, "org-affiliation-restrictions", restrictionId.toString());
        expect(actor, delete("/api/v1/teams/{team}/org-affiliation-restrictions/{id}", key, restrictionId), 204);
        // 取下げ側の制限行（別の向き）は残るので、解除した招待の制限だけが消えたことを見る
        assertThat(inTx(() -> countRestrictions(declined.id(), team.id()))).isZero();
    }

    // =====================================================================
    // 拒否
    // =====================================================================

    @ParameterizedTest
    @ValueSource(strings = {"SLUG", "ID"})
    @DisplayName("拒否: 付与なし MEMBER・未所属・SYSTEM_ADMIN だけ・同じ組織に加盟する別チームの ADMIN は8本すべて 403 で副作用なし")
    void 加盟操作者でなければ8本すべて403(String keyKind) throws Exception {
        Fixture fixture = newFixture();
        OrgFx common = inTx(this::newOrg);
        List<Long> actors = inTx(() -> {
            long member = newUser();
            long outsider = newUser();
            long systemAdmin = newUser();
            long sibling = newUser();
            TeamFx siblingTeam = newTeam();
            insertMembershipRow(siblingTeam.id(), fixture.org.id(), "ACTIVE", "TEAM_APPLY", null, LocalDateTime.now());
            // 対象チームと別チームが、共通の組織にどちらも ACTIVE で加盟している
            insertMembershipRow(fixture.team.id(), common.id(), "ACTIVE", "TEAM_APPLY", null, LocalDateTime.now());
            insertMembershipRow(siblingTeam.id(), common.id(), "ACTIVE", "TEAM_APPLY", null, LocalDateTime.now());
            makeTeamMember(member, fixture.team.id());
            makeSystemAdmin(systemAdmin);
            systemAdminActors.add(systemAdmin);
            makeTeamAdmin(sibling, siblingTeam.id());
            return List.of(member, outsider, systemAdmin, sibling);
        });
        OrgFx target = inTx(this::newOrg);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM team_org_memberships WHERE organization_id = ? AND status = 'ACTIVE'",
                Long.class, common.id())).as("前提: 2チームが共通の組織に ACTIVE で加盟").isEqualTo(2L);

        for (long actor : actors) {
            for (MockHttpServletRequestBuilder request : allRequests(key(fixture.team, keyKind), target,
                    fixture.applicationId, fixture.inviteId, fixture.restrictionId)) {
                assertDenied(fixture, actor, request, 403, "COMMON_002");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"SLUG", "ID"})
    @DisplayName("拒否: 非公開チームで権限ロールだけ残った人は、一覧3本が 403 COMMON_002（在籍する ADMIN は 200）")
    void 非公開チームで権限だけ残った人は一覧が403(String keyKind) throws Exception {
        Fixture fixture = newFixture();
        long leftover = inTx(() -> {
            long u = newUser();
            com.mannschaft.app.support.test.MembershipTestHelper.insertUserRole(
                    em, u, "ADMIN", fixture.team.id(), null);
            makeTeamPrivate(fixture.team.id());
            return u;
        });
        String key = key(fixture.team, keyKind);

        for (String path : List.of("org-applications", "org-invites", "org-affiliation-restrictions")) {
            expect(fixture.admin, get("/api/v1/teams/{team}/" + path, key), 200);
            assertDenied(fixture, leftover, get("/api/v1/teams/{team}/" + path, key), 403, "COMMON_002");
        }
    }

    // =====================================================================
    // 越境・存在しない対象
    // =====================================================================

    @Test
    @DisplayName("越境: 他チームの実在 ID と存在しない ID は、slug でも数値 ID でも同じ 404（TEAM_070／COMMON_005）で副作用なし")
    void 越境は存在しないIDと同じ404() throws Exception {
        Fixture fixture = newFixture();
        TeamFx other = inTx(this::newTeam);
        long otherAdmin = inTx(() -> {
            long u = newUser();
            makeTeamAdmin(u, other.id());
            return u;
        });
        List<CrossCase> bySlug = crossCases(key(other, "SLUG"), fixture);
        List<CrossCase> byId = crossCases(key(other, "ID"), fixture);

        for (int i = 0; i < bySlug.size(); i++) {
            List<String> crossedBodies = new ArrayList<>();
            for (CrossCase c : List.of(bySlug.get(i), byId.get(i))) {
                String crossed = assertDenied(fixture, otherAdmin, c.crossed(), 404, c.code());
                String missing = assertDenied(fixture, otherAdmin, c.missing(), 404, c.code());
                assertThat(crossed).as("越境と不存在は本文まで同じ").isEqualTo(missing);
                crossedBodies.add(crossed);
            }
            assertThat(crossedBodies.get(0)).as("slug と数値 ID は本文まで同じ").isEqualTo(crossedBodies.get(1));
        }
    }

    private record CrossCase(MockHttpServletRequestBuilder crossed, MockHttpServletRequestBuilder missing,
                             String code) {
    }

    private static List<CrossCase> crossCases(String key, Fixture fixture) {
        return List.of(
                new CrossCase(delete("/api/v1/teams/{team}/org-applications/{id}", key, fixture.applicationId),
                        delete("/api/v1/teams/{team}/org-applications/{id}", key, MISSING_ID), "TEAM_070"),
                new CrossCase(post("/api/v1/teams/{team}/org-invites/{id}/accept", key, fixture.inviteId),
                        post("/api/v1/teams/{team}/org-invites/{id}/accept", key, MISSING_ID), "TEAM_070"),
                new CrossCase(rejectRequest(key, fixture.inviteId), rejectRequest(key, MISSING_ID), "TEAM_070"),
                new CrossCase(
                        delete("/api/v1/teams/{team}/org-affiliation-restrictions/{id}", key, fixture.restrictionId),
                        delete("/api/v1/teams/{team}/org-affiliation-restrictions/{id}", key, UUID.randomUUID()),
                        "COMMON_005"));
    }

    @Test
    @DisplayName("存在しないチームの slug は8本すべて 404 で副作用なし")
    void 存在しないslugは404() throws Exception {
        Fixture fixture = newFixture();
        OrgFx target = inTx(this::newOrg);
        Snapshot before = snapshot();

        for (MockHttpServletRequestBuilder request : allRequests("af-t-no-such-team", target,
                fixture.applicationId, fixture.inviteId, fixture.restrictionId)) {
            expect(fixture.admin, request, 404);
        }
        assertThat(snapshot()).isEqualTo(before);
    }

    // =====================================================================
    // 内部
    // =====================================================================

    private record Fixture(TeamFx team, OrgFx org, long admin, long applicationId, long inviteId,
                           UUID restrictionId) {
    }

    private record Snapshot(List<Map<String, Object>> memberships, List<Map<String, Object>> restrictions,
                            List<Map<String, Object>> outbox, List<Map<String, Object>> audits) {
    }

    /**
     * 申請中・招待中・制限の3つを持つチームを確定する。申請は実 API で作り、
     * 同じ {@link #snapshot()} が通知 outbox と監査の増加を捉えること（陽性対照）を先に確かめる。
     */
    private Fixture newFixture() throws Exception {
        TeamFx team = inTx(this::newTeam);
        OrgFx org = inTx(this::newOrg);
        OrgFx inviting = inTx(this::newOrg);
        OrgFx blocked = inTx(this::newOrg);
        long admin = inTx(() -> {
            long u = newUser();
            makeTeamAdmin(u, team.id());
            makeOrgAdmin(newUser(), org.id());
            return u;
        });
        Snapshot empty = snapshot();
        MvcResult created = expect(admin, applyRequest(team.slug(), org), 201);
        long applicationId = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("id").asLong();
        Snapshot applied = snapshot();
        assertThat(applied.outbox()).as("陽性対照: 成功は通知を予約する").hasSizeGreaterThan(empty.outbox().size());
        assertThat(applied.audits()).as("陽性対照: 成功は監査を残す").hasSizeGreaterThan(empty.audits().size());

        long inviteId = inTx(() -> invite(team, inviting));
        long declinedId = inTx(() -> invite(team, blocked));
        expect(admin, rejectRequest(team.slug(), declinedId), 200);
        UUID restrictionId = inTx(() -> restrictionIdOf(blocked.id(), team.id(), "ORG_INVITE"));
        assertThat(restrictionId).isNotNull();
        return new Fixture(team, org, admin, applicationId, inviteId, restrictionId);
    }

    private List<MockHttpServletRequestBuilder> allRequests(String key, OrgFx target, long applicationId,
                                                            long inviteId, UUID restrictionId) throws Exception {
        List<MockHttpServletRequestBuilder> requests = new ArrayList<>();
        requests.add(applyRequest(key, target));
        requests.add(get("/api/v1/teams/{team}/org-applications", key));
        requests.add(delete("/api/v1/teams/{team}/org-applications/{id}", key, applicationId));
        requests.add(get("/api/v1/teams/{team}/org-invites", key));
        requests.add(post("/api/v1/teams/{team}/org-invites/{id}/accept", key, inviteId));
        requests.add(rejectRequest(key, inviteId));
        requests.add(get("/api/v1/teams/{team}/org-affiliation-restrictions", key));
        requests.add(delete("/api/v1/teams/{team}/org-affiliation-restrictions/{id}", key, restrictionId));
        return requests;
    }

    private MockHttpServletRequestBuilder applyRequest(String key, OrgFx org) throws Exception {
        return post("/api/v1/teams/{team}/org-applications", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("organizationSlug", org.slug())));
    }

    private static MockHttpServletRequestBuilder rejectRequest(String key, long inviteId) {
        return post("/api/v1/teams/{team}/org-invites/{id}/reject", key, inviteId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"block\":true}");
    }

    private long invite(TeamFx team, OrgFx org) {
        return insertMembershipRow(team.id(), org.id(), "PENDING", "ORG_INVITE", null, LocalDateTime.now());
    }

    private static String key(TeamFx team, String keyKind) {
        return keyKind.equals("ID") ? Long.toString(team.id()) : team.slug();
    }

    private MvcResult expect(long actor, MockHttpServletRequestBuilder request, int status) throws Exception {
        List<SimpleGrantedAuthority> authorities = new ArrayList<>();
        authorities.add(new SimpleGrantedAuthority("ROLE_MEMBER"));
        if (systemAdminActors.contains(actor)) {
            authorities.add(new SimpleGrantedAuthority("ROLE_SYSTEM_ADMIN"));
        }
        MvcResult result = mockMvc.perform(request.with(user(String.valueOf(actor)).authorities(authorities)))
                .andReturn();
        assertThat(result.getResponse().getStatus())
                .as("%s %s → %s", result.getRequest().getMethod(), result.getRequest().getRequestURI(),
                        result.getResponse().getContentAsString())
                .isEqualTo(status);
        return result;
    }

    /**
     * 一覧を slug と数値 ID の両方で取得し、どちらも登録済みの行（{@code expectedIds}）だけを返し、
     * 本文まで一致することを確かめる。
     */
    private void assertSameList(long actor, TeamFx team, String path, String... expectedIds) throws Exception {
        List<JsonNode> bodies = new ArrayList<>();
        for (String keyKind : List.of("SLUG", "ID")) {
            JsonNode body = objectMapper.readTree(
                    expect(actor, get("/api/v1/teams/{team}/" + path, key(team, keyKind)), 200)
                            .getResponse().getContentAsString());
            List<String> ids = new ArrayList<>();
            body.path("data").forEach(row -> ids.add(row.path("id").asText()));
            assertThat(ids).as("%s（%s）は登録済みの行だけを返す（空でない）: %s", path, keyKind, body).containsExactlyInAnyOrder(expectedIds);
            assertThat(body.path("meta").path("total").asLong(-1)).as("%s（%s）の総件数", path, keyKind)
                    .isEqualTo(expectedIds.length);
            bodies.add(body);
        }
        assertThat(bodies.get(0)).as("%s は slug と数値 ID で本文まで同じ", path).isEqualTo(bodies.get(1));
    }

    private String assertDenied(Fixture fixture, long actor, MockHttpServletRequestBuilder request,
                                int status, String code) throws Exception {
        Snapshot before = snapshot();
        String body = expect(actor, request, status).getResponse().getContentAsString();
        assertThat(objectMapper.readTree(body).path("error").path("code").asText()).isEqualTo(code);
        assertThat(snapshot()).as("拒否は行・制限・通知・監査を変えない（チーム %s）", fixture.team.slug())
                .isEqualTo(before);
        return body;
    }

    /** コミット済みの行を読む（テストメソッドにトランザクションは無い）。binary 列は比較できる文字列にする。 */
    private Snapshot snapshot() {
        return new Snapshot(
                rows("SELECT * FROM team_org_memberships ORDER BY id"),
                rows("SELECT * FROM team_org_affiliation_restrictions ORDER BY id"),
                rows("SELECT * FROM team_notification_outbox ORDER BY id"),
                rows("SELECT * FROM audit_logs WHERE LEFT(event_type, 9) = 'TEAM_ORG_' ORDER BY id"));
    }

    private List<Map<String, Object>> rows(String sql) {
        List<Map<String, Object>> rows = jdbc.queryForList(sql);
        rows.forEach(row -> row.replaceAll(
                (column, value) -> value instanceof byte[] bytes ? java.util.HexFormat.of().formatHex(bytes) : value));
        return rows;
    }

    private long count(String table, long teamId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE team_id = ?", Long.class, teamId);
    }

    private <T> T inTx(Supplier<T> action) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            T result = action.get();
            em.flush();
            return result;
        });
    }
}
