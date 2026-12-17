package com.mannschaft.app.support.test.scopecontent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261124-0159 PR-ALIC-BE 試練: アリシゼーションで確定した、在籍を失って {@code user_roles} のロールだけが残った
 * 元管理者への非公開チームの露出（ALIC-1・2・3・6）の回帰テスト（F00 §20.2 規則 9・§20.4）。
 *
 * <p>非公開チーム（{@code MEMBERS_AND_ABOVE}）では元管理者は部外者と同一の応答（status・error.code・error.message）。
 * 公開チームでは本戦役前どおりロールだけで通る（規則 9 の「公開側のチームでは従来どおり」。対で固定する）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-ALIC-BE: 元管理者（ロールだけ）への非公開チームの露出の回帰")
class RoleOnlyAdminAlicizationRegressionIT extends AbstractMySqlIntegrationTest {

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;

    private TransactionTemplate tx;
    private ScopeContentFixture fixture;
    /** 在籍なし・チームの ADMIN ロールだけが残った元管理者。 */
    private Long roleOnlyAdmin;
    /** 参加申請の申請者（チームに所属しない）。 */
    private Long requester;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        fixture = tx.execute(t -> ScopeContentFixture.create(em));
        roleOnlyAdmin = fixture.user(Actor.ADMIN) + 10;
        requester = fixture.user(Actor.ADMIN) + 11;
        tx.executeWithoutResult(t -> {
            MembershipTestHelper.insertActiveUser(em, roleOnlyAdmin);
            MembershipTestHelper.insertUserRole(em, roleOnlyAdmin, "ADMIN", fixture.teamId, null);
            MembershipTestHelper.insertActiveUser(em, requester);
            em.createNativeQuery("INSERT INTO join_requests (id, team_id, requester_user_id, message, status, "
                            + "created_at, updated_at) "
                            + "VALUES (UUID_TO_BIN(UUID()), :team, :user, :msg, 'PENDING', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))")
                    .setParameter("team", fixture.teamId).setParameter("user", requester)
                    .setParameter("msg", "alic-join-request-message").executeUpdate();
            em.flush();
        });
    }

    @AfterEach
    void tearDown() {
        List<Long> extras = List.of(roleOnlyAdmin, requester);
        tx.executeWithoutResult(t -> {
            em.createNativeQuery("DELETE FROM join_requests WHERE team_id = :team")
                    .setParameter("team", fixture.teamId).executeUpdate();
            em.createNativeQuery("DELETE FROM user_roles WHERE user_id IN (:ids)").setParameter("ids", extras)
                    .executeUpdate();
            em.createNativeQuery("DELETE FROM users WHERE id IN (:ids)").setParameter("ids", extras).executeUpdate();
            fixture.delete(em);
        });
    }

    private void teamVisibility(String visibility) {
        tx.executeWithoutResult(t -> ScopeContentFixture.setTeamVisibility(em, fixture.teamId, visibility));
    }

    private Reply call(String path, Long userId) throws Exception {
        MvcResult result = mvc.perform(get(path).with(user(String.valueOf(userId)))).andReturn();
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode json = body.isBlank() ? objectMapper.createObjectNode() : objectMapper.readTree(body);
        JsonNode error = json.path("error");
        return new Reply(result.getResponse().getStatus(),
                error.path("code").isMissingNode() ? null : error.path("code").asText(),
                error.path("message").isMissingNode() ? null : error.path("message").asText(), body, json);
    }

    private String path(String template) {
        return template.replace("{teamId}", String.valueOf(fixture.teamId)).replace("{slug}", fixture.teamSlug);
    }

    private void assertSameAsOutsider(String template) throws Exception {
        String p = path(template);
        Reply outsider = call(p, fixture.user(Actor.OUTSIDER));
        Reply stale = call(p, roleOnlyAdmin);
        assertThat(outsider.status()).as("%s 部外者は拒否: %s", p, outsider).isIn(403, 404);
        assertThat(stale.same(outsider)).as("%s 元管理者は部外者と同一応答: stale=%s outsider=%s", p, stale, outsider)
                .isTrue();
        Reply admin = call(p, fixture.user(Actor.ADMIN));
        assertThat(admin.status()).as("%s 在籍のある ADMIN は本戦役前どおり 2xx: %s", p, admin).isBetween(200, 299);
    }

    // ───────── ALIC-1 ─────────

    @Test
    @DisplayName("V-ALIC-BE-2: 非公開チームの参加申請一覧は、元管理者に部外者と同一の 404 を返し、申請者・申請文を返さない")
    void 参加申請一覧は元管理者に返さない() throws Exception {
        String p = path("/api/v1/teams/{teamId}/join-requests");
        Reply stale = call(p, roleOnlyAdmin);
        Reply outsider = call(p, fixture.user(Actor.OUTSIDER));
        assertThat(outsider.status()).isEqualTo(404);
        assertThat(stale.same(outsider)).as("stale=%s outsider=%s", stale, outsider).isTrue();
        assertThat(stale.body()).doesNotContain("alic-join-request-message").doesNotContain(String.valueOf(requester));
        Reply admin = call(p, fixture.user(Actor.ADMIN));
        assertThat(admin.status()).isEqualTo(200);
        assertThat(admin.body()).contains("alic-join-request-message");
    }

    @Test
    @DisplayName("V-ALIC-BE-3: 公開チームでは参加申請一覧の判定は本戦役前どおり（ロールだけの管理者も 200・部外者は 403）")
    void 公開チームの参加申請一覧は従来どおり() throws Exception {
        teamVisibility("PUBLIC");
        String p = path("/api/v1/teams/{teamId}/join-requests");
        assertThat(call(p, roleOnlyAdmin).status()).isEqualTo(200);
        assertThat(call(p, fixture.user(Actor.OUTSIDER)).status()).isEqualTo(403);
    }

    // ───────── ALIC-2 ─────────

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "/api/v1/teams/{teamId}/circulations/stats",
            "/api/v1/teams/{teamId}/blog/settings",
            "/api/v1/teams/{slug}/transfer-ownership-offers/pending",
            "/api/v1/teams/{slug}/invite-reissue-requests",
            "/api/v1/teams/{teamId}/schedule-keeps",
    })
    @DisplayName("V-ALIC-BE-4: 管理者向けの GET（回覧統計・ブログ設定・委譲打診・再招待依頼・キープ一覧）は元管理者に部外者と同一応答")
    void 管理者向けのGETは元管理者に部外者と同一応答(String template) throws Exception {
        assertSameAsOutsider(template);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "/api/v1/teams/{teamId}/circulations/stats",
            "/api/v1/teams/{teamId}/blog/settings",
            "/api/v1/teams/{slug}/transfer-ownership-offers/pending",
            "/api/v1/teams/{slug}/invite-reissue-requests",
            "/api/v1/teams/{teamId}/schedule-keeps",
    })
    @DisplayName("V-ALIC-BE-5: 公開チームでは同じ GET の判定は本戦役前どおり（ロールだけの管理者も 2xx）")
    void 公開チームでは本戦役前どおり(String template) throws Exception {
        teamVisibility("PUBLIC");
        Reply stale = call(path(template), roleOnlyAdmin);
        assertThat(stale.status()).as("%s %s", template, stale).isBetween(200, 299);
    }

    // ───────── ALIC-3 ─────────

    @Test
    @DisplayName("V-ALIC-BE-6: /me/teams は上限を越える非公開チームを元管理者に返さない（公開チームなら返す）")
    void 自分のチーム一覧から外す() throws Exception {
        Reply priv = call("/api/v1/me/teams", roleOnlyAdmin);
        assertThat(priv.status()).isEqualTo(200);
        assertThat(teamIds(priv.json())).doesNotContain(fixture.teamId);
        assertThat(priv.body()).doesNotContain(fixture.teamSlug);
        teamVisibility("PUBLIC");
        assertThat(teamIds(call("/api/v1/me/teams", roleOnlyAdmin).json())).contains(fixture.teamId);
        assertThat(teamIds(call("/api/v1/me/teams", fixture.user(Actor.ADMIN)).json())).contains(fixture.teamId);
    }

    @Test
    @DisplayName("V-ALIC-BE-7: /me/permissions は上限を越える非公開チームで部外者と同じ応答（ロール名・権限・管理者の旗）")
    void 自分の権限は部外者と同じ() throws Exception {
        String p = path("/api/v1/teams/{slug}/me/permissions");
        Reply stale = call(p, roleOnlyAdmin);
        Reply outsider = call(p, fixture.user(Actor.OUTSIDER));
        assertThat(stale.status()).isEqualTo(outsider.status());
        assertThat(stale.json().path("data")).isEqualTo(outsider.json().path("data"));
        teamVisibility("PUBLIC");
        Reply pub = call(p, roleOnlyAdmin);
        assertThat(pub.json().path("data").path("scopeAdmin").asBoolean()).as("公開チームでは従来どおり").isTrue();
    }

    @Test
    @DisplayName("V-ALIC-BE-8: 業務アラートは上限を越える非公開チームを外し、管理チームが残らなければ部外者と同一応答")
    void 業務アラートから外す() throws Exception {
        String p = "/api/v1/admin/business-alerts/summary";
        Reply stale = call(p, roleOnlyAdmin);
        Reply outsider = call(p, fixture.user(Actor.OUTSIDER));
        assertThat(stale.same(outsider)).as("stale=%s outsider=%s", stale, outsider).isTrue();
        assertThat(stale.body()).doesNotContain("上限試練チーム");
        teamVisibility("PUBLIC");
        Reply pub = call(p, roleOnlyAdmin);
        assertThat(pub.status()).as("公開チームでは従来どおり: %s", pub).isEqualTo(200);
    }

    // ───────── ALIC-6 ─────────

    @Test
    @DisplayName("V-ALIC-BE-9: 非公開チームのメンバー一覧と人数に、在籍の無いロールだけの人（元管理者・GUEST）を出さない")
    void メンバー一覧と人数() throws Exception {
        Reply members = call(path("/api/v1/teams/{slug}/members?size=100"), fixture.user(Actor.ADMIN));
        assertThat(members.status()).isEqualTo(200);
        List<Long> ids = new ArrayList<>();
        members.json().path("data").forEach(m -> ids.add(m.path("userId").asLong()));
        assertThat(ids).contains(fixture.user(Actor.ADMIN), fixture.user(Actor.MEMBER))
                .doesNotContain(roleOnlyAdmin, fixture.user(Actor.GUEST));
        long total = members.json().path("meta").path("totalElements").asLong();
        assertThat(total).isEqualTo(ids.size());

        Reply detail = call(path("/api/v1/teams/{slug}"), fixture.user(Actor.ADMIN));
        int detailCount = detail.json().path("data").path("metadata").path("memberCount").asInt(-1);
        assertThat(detailCount).as("チーム詳細の人数は一覧と同じ: %s", detail.body()).isEqualTo(ids.size());

        Reply mine = call("/api/v1/me/teams", fixture.user(Actor.ADMIN));
        int mineCount = -1;
        for (JsonNode t : mine.json().path("data")) {
            if (t.path("id").asLong() == fixture.teamId) {
                mineCount = t.path("memberCount").asInt(-1);
            }
        }
        assertThat(mineCount).as("/me/teams の人数もチーム詳細と同じ: %s", mine.body()).isEqualTo(detailCount);
    }

    @Test
    @DisplayName("V-ALIC-BE-10: 公開チームのメンバー一覧は本戦役前どおり（ロールの人も一覧に出る）")
    void 公開チームのメンバー一覧は従来どおり() throws Exception {
        teamVisibility("PUBLIC");
        Reply members = call(path("/api/v1/teams/{slug}/members?size=100"), fixture.user(Actor.ADMIN));
        List<Long> ids = new ArrayList<>();
        members.json().path("data").forEach(m -> ids.add(m.path("userId").asLong()));
        assertThat(ids).contains(roleOnlyAdmin, fixture.user(Actor.GUEST));
    }

    private static List<Long> teamIds(JsonNode json) {
        List<Long> ids = new ArrayList<>();
        json.path("data").forEach(t -> ids.add(t.path("id").asLong()));
        return ids;
    }

    record Reply(int status, String code, String message, String body, JsonNode json) {
        boolean same(Reply other) {
            return status == other.status && Objects.equals(code, other.code) && Objects.equals(message, other.message);
        }

        @Override
        public String toString() {
            return status + "/" + code + "/" + message;
        }
    }
}
