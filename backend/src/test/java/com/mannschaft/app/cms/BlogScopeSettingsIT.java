package com.mannschaft.app.cms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261207-0833（掲載申請モデル PR-S）: チーム／組織のブログ設定（承認不要設定）の API 契約（試練）。
 *
 * <p>仕様 F06.1 {@code blog_scope_settings}・API 表: 取得・変更できるのはスコープ管理者（ADMIN、{@code MANAGE_CONTENT} を
 * 持つ DEPUTY_ADMIN）だけ。所属者で権限不足（MEMBER・MANAGE_CONTENT の無い DEPUTY・SUPPORTER）は 403、部外者・他テナントの
 * ADMIN・SYSTEM_ADMIN 単独・不存在のスコープは 404。行が無いスコープは OFF（version 0）。version 不一致は 409 CMS_009。</p>
 *
 * <p>DEPUTY_ADMIN の {@code MANAGE_CONTENT} は既定（{@code role_permissions.is_default = 1}）で付くため、トランザクション内で
 * 既定付与を外し、明示付与した DEPUTY だけが持つ状態で判定する（BlogPostDirectWriteScopeManagerIT と同じ型）。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261207-0833 チーム・組織のブログ設定（承認不要設定）の API 契約（試練）")
class BlogScopeSettingsIT extends AbstractMySqlIntegrationTest {

    private static final String MANAGE_CONTENT = "MANAGE_CONTENT";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @PersistenceContext
    private EntityManager em;

    private String key;
    private Long teamId;
    private Long orgId;
    private Long otherTeamId;
    private Long otherOrgId;

    private Long teamAdminId;
    private Long teamDeputyId;
    private Long teamDeputyNoContentId;
    private Long teamMemberId;
    private Long teamSupporterId;
    private Long sysAdminId;
    private Long foreignAdminId;
    private Long orgAdminId;
    private Long orgDeputyId;
    private Long orgDeputyNoContentId;
    private Long orgMemberId;
    private Long foreignOrgAdminId;

    enum Scope { TEAM, ORGANIZATION }

    @BeforeEach
    void setUp() {
        key = UUID.randomUUID().toString().substring(0, 8);
        teamId = TeamOrgFixtureHelper.insertTeam(em, "設定のチーム", "bss-team-" + key);
        orgId = TeamOrgFixtureHelper.insertOrganization(em, "設定の組織", "bss-org-" + key);
        otherTeamId = TeamOrgFixtureHelper.insertTeam(em, "他テナントのチーム", "bss-other-team-" + key);
        otherOrgId = TeamOrgFixtureHelper.insertOrganization(em, "他テナントの組織", "bss-other-org-" + key);

        teamAdminId = saveUser("team-admin");
        teamDeputyId = saveUser("team-deputy");
        teamDeputyNoContentId = saveUser("team-deputy-nc");
        teamMemberId = saveUser("team-member");
        teamSupporterId = saveUser("team-supporter");
        sysAdminId = saveUser("sysadmin");
        foreignAdminId = saveUser("foreign-admin");
        orgAdminId = saveUser("org-admin");
        orgDeputyId = saveUser("org-deputy");
        orgDeputyNoContentId = saveUser("org-deputy-nc");
        orgMemberId = saveUser("org-member");
        foreignOrgAdminId = saveUser("foreign-org-admin");

        // DEPUTY_ADMIN の MANAGE_CONTENT の既定付与を外す（トランザクション内。テスト終了で巻き戻る）
        em.createNativeQuery("UPDATE role_permissions rp JOIN roles r ON r.id = rp.role_id "
                        + "JOIN permissions p ON p.id = rp.permission_id SET rp.is_default = 0 "
                        + "WHERE r.name = 'DEPUTY_ADMIN' AND p.name = :pn")
                .setParameter("pn", MANAGE_CONTENT).executeUpdate();

        scopeRole(teamAdminId, "ADMIN", Scope.TEAM, teamId);
        scopeRole(teamDeputyId, "DEPUTY_ADMIN", Scope.TEAM, teamId);
        MembershipTestHelper.grantTeamDeputyPermission(em, teamDeputyId, teamId, MANAGE_CONTENT);
        scopeRole(teamDeputyNoContentId, "DEPUTY_ADMIN", Scope.TEAM, teamId);
        MembershipTestHelper.insertMembership(em, teamMemberId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, teamSupporterId, ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
        MembershipTestHelper.insertUserRole(em, sysAdminId, "SYSTEM_ADMIN", null, null);
        scopeRole(foreignAdminId, "ADMIN", Scope.TEAM, otherTeamId);

        scopeRole(orgAdminId, "ADMIN", Scope.ORGANIZATION, orgId);
        scopeRole(orgDeputyId, "DEPUTY_ADMIN", Scope.ORGANIZATION, orgId);
        MembershipTestHelper.grantOrganizationDeputyPermission(em, orgDeputyId, orgId, MANAGE_CONTENT);
        scopeRole(orgDeputyNoContentId, "DEPUTY_ADMIN", Scope.ORGANIZATION, orgId);
        MembershipTestHelper.insertMembership(em, orgMemberId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        scopeRole(foreignOrgAdminId, "ADMIN", Scope.ORGANIZATION, otherOrgId);
        em.flush();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 既定値と保存
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("既定値と保存（ADMIN）")
    class DefaultAndSave {

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("行が無いスコープは OFF（publicationAutoApprove=false・version=0）で返り、取得しても行を作らない")
        void 行が無ければ既定値(Scope scope) throws Exception {
            MvcResult result = perform(get(path(scope, scopeId(scope))), admin(scope));

            assertThat(result.getResponse().getStatus()).isEqualTo(200);
            JsonNode data = data(result);
            assertThat(data.path("publicationAutoApprove").asBoolean(true)).isFalse();
            assertThat(data.path("version").asInt(-1)).isZero();
            assertThat(rowCount()).isZero();
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("ADMIN は version=0 で ON に保存でき（行ができ version=1）、取得で ON が返る。続けて version=1 で OFF に戻せる")
        void 保存と再取得(Scope scope) throws Exception {
            MvcResult saved = perform(put(path(scope, scopeId(scope))), admin(scope), body(true, 0));
            assertThat(saved.getResponse().getStatus()).isEqualTo(200);
            assertThat(data(saved).path("publicationAutoApprove").asBoolean()).isTrue();
            assertThat(data(saved).path("version").asInt()).isEqualTo(1);
            assertThat(rowCount()).isEqualTo(1);

            JsonNode fetched = data(perform(get(path(scope, scopeId(scope))), admin(scope)));
            assertThat(fetched.path("publicationAutoApprove").asBoolean()).isTrue();
            assertThat(fetched.path("version").asInt()).isEqualTo(1);

            MvcResult off = perform(put(path(scope, scopeId(scope))), admin(scope), body(false, 1));
            assertThat(off.getResponse().getStatus()).isEqualTo(200);
            assertThat(data(off).path("publicationAutoApprove").asBoolean(true)).isFalse();
            assertThat(data(off).path("version").asInt()).isEqualTo(2);
            assertThat(rowCount()).isEqualTo(1);
            assertThat(storedFlag(scope, scopeId(scope))).isEqualTo("0");
        }

        @Test
        @DisplayName("slug でも取得・更新できる（パス変数は数値 ID と slug の両方）")
        void slugでも扱える() throws Exception {
            MvcResult saved = perform(put("/api/v1/teams/bss-team-" + key + "/blog/settings"), teamAdminId, body(true, 0));
            assertThat(saved.getResponse().getStatus()).isEqualTo(200);
            assertThat(storedFlag(Scope.TEAM, teamId)).isEqualTo("1");

            MvcResult org = perform(get("/api/v1/organizations/bss-org-" + key + "/blog/settings"), orgAdminId);
            assertThat(org.getResponse().getStatus()).isEqualTo(200);
        }

        @Test
        @DisplayName("スコープごとに独立: チームを ON にしても、他のチーム・同じ ID の組織は OFF のまま")
        void スコープごとに独立() throws Exception {
            perform(put(path(Scope.TEAM, teamId)), teamAdminId, body(true, 0));

            JsonNode other = data(perform(get(path(Scope.TEAM, otherTeamId)), foreignAdminId));
            assertThat(other.path("publicationAutoApprove").asBoolean(true)).isFalse();
            JsonNode org = data(perform(get(path(Scope.ORGANIZATION, orgId)), orgAdminId));
            assertThat(org.path("publicationAutoApprove").asBoolean(true)).isFalse();
            assertThat(rowCount()).isEqualTo(1);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 楽観的ロック
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("楽観的ロック（version 不一致は 409 CMS_009）")
    class OptimisticLock {

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("行が無いのに version=1 を送ると 409 CMS_009 で行を作らない")
        void 行が無いのにversion不一致(Scope scope) throws Exception {
            MvcResult result = perform(put(path(scope, scopeId(scope))), admin(scope), body(true, 1));
            assertThat(outcome(result)).isEqualTo("409 CMS_009");
            assertThat(rowCount()).isZero();
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("行があるのに古い version（0）を送ると 409 CMS_009 で値は変わらない")
        void 古いversion(Scope scope) throws Exception {
            perform(put(path(scope, scopeId(scope))), admin(scope), body(true, 0));

            MvcResult stale = perform(put(path(scope, scopeId(scope))), admin(scope), body(false, 0));
            assertThat(outcome(stale)).isEqualTo("409 CMS_009");
            assertThat(storedFlag(scope, scopeId(scope))).isEqualTo("1");
        }

        @Test
        @DisplayName("必須項目（publicationAutoApprove・version）が無い更新は 400 で行を作らない")
        void 必須項目なしは400() throws Exception {
            Map<String, Object> onlyFlag = new LinkedHashMap<>();
            onlyFlag.put("publicationAutoApprove", true);
            MvcResult noVersion = perform(put(path(Scope.TEAM, teamId)), teamAdminId, onlyFlag);
            assertThat(noVersion.getResponse().getStatus()).isEqualTo(400);

            Map<String, Object> onlyVersion = new LinkedHashMap<>();
            onlyVersion.put("version", 0);
            MvcResult noFlag = perform(put(path(Scope.TEAM, teamId)), teamAdminId, onlyVersion);
            assertThat(noFlag.getResponse().getStatus()).isEqualTo(400);
            assertThat(rowCount()).isZero();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 権限（ロール横断・他テナント）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("権限: スコープ管理者だけ。所属者は 403、部外者・他テナント・SYSTEM_ADMIN 単独・不存在は 404")
    class Authorization {

        @Test
        @DisplayName("チーム: ADMIN・MANAGE_CONTENT の DEPUTY は取得・更新とも 200")
        void チームの管理者は通る() throws Exception {
            assertThat(outcome(perform(get(path(Scope.TEAM, teamId)), teamAdminId))).isEqualTo("200");
            assertThat(outcome(perform(get(path(Scope.TEAM, teamId)), teamDeputyId))).isEqualTo("200");
            assertThat(outcome(perform(put(path(Scope.TEAM, teamId)), teamDeputyId, body(true, 0)))).isEqualTo("200");
            assertThat(storedFlag(Scope.TEAM, teamId)).isEqualTo("1");
        }

        @Test
        @DisplayName("組織: ADMIN・MANAGE_CONTENT の DEPUTY は取得・更新とも 200")
        void 組織の管理者は通る() throws Exception {
            assertThat(outcome(perform(get(path(Scope.ORGANIZATION, orgId)), orgAdminId))).isEqualTo("200");
            assertThat(outcome(perform(get(path(Scope.ORGANIZATION, orgId)), orgDeputyId))).isEqualTo("200");
            assertThat(outcome(perform(put(path(Scope.ORGANIZATION, orgId)), orgDeputyId, body(true, 0))))
                    .isEqualTo("200");
            assertThat(storedFlag(Scope.ORGANIZATION, orgId)).isEqualTo("1");
        }

        @Test
        @DisplayName("チーム: MANAGE_CONTENT の無い DEPUTY・MEMBER・SUPPORTER は取得・更新とも 403 で行を作らない")
        void チームの所属者は403() throws Exception {
            for (Long viewer : new Long[] {teamDeputyNoContentId, teamMemberId, teamSupporterId}) {
                assertThat(outcome(perform(get(path(Scope.TEAM, teamId)), viewer)))
                        .as("GET viewer=%s", viewer).isEqualTo("403 COMMON_002");
                assertThat(outcome(perform(put(path(Scope.TEAM, teamId)), viewer, body(true, 0))))
                        .as("PUT viewer=%s", viewer).isEqualTo("403 COMMON_002");
            }
            assertThat(rowCount()).isZero();
        }

        @Test
        @DisplayName("組織: MANAGE_CONTENT の無い DEPUTY・MEMBER は取得・更新とも 403 で行を作らない")
        void 組織の所属者は403() throws Exception {
            for (Long viewer : new Long[] {orgDeputyNoContentId, orgMemberId}) {
                assertThat(outcome(perform(get(path(Scope.ORGANIZATION, orgId)), viewer)))
                        .as("GET viewer=%s", viewer).isEqualTo("403 COMMON_002");
                assertThat(outcome(perform(put(path(Scope.ORGANIZATION, orgId)), viewer, body(true, 0))))
                        .as("PUT viewer=%s", viewer).isEqualTo("403 COMMON_002");
            }
            assertThat(rowCount()).isZero();
        }

        @Test
        @DisplayName("チーム: 他テナントの ADMIN・SYSTEM_ADMIN 単独・組織の ADMIN（チームに所属なし）は 404 CMS_024 で行を作らない")
        void チームの部外者は404() throws Exception {
            for (Long viewer : new Long[] {foreignAdminId, sysAdminId, orgAdminId}) {
                assertThat(outcome(perform(get(path(Scope.TEAM, teamId)), viewer)))
                        .as("GET viewer=%s", viewer).isEqualTo("404 CMS_024");
                assertThat(outcome(perform(put(path(Scope.TEAM, teamId)), viewer, body(true, 0))))
                        .as("PUT viewer=%s", viewer).isEqualTo("404 CMS_024");
            }
            assertThat(rowCount()).isZero();
        }

        @Test
        @DisplayName("組織: 他テナントの ADMIN・SYSTEM_ADMIN 単独・チームの ADMIN（組織に所属なし）は 404 CMS_025 で行を作らない")
        void 組織の部外者は404() throws Exception {
            for (Long viewer : new Long[] {foreignOrgAdminId, sysAdminId, teamAdminId}) {
                assertThat(outcome(perform(get(path(Scope.ORGANIZATION, orgId)), viewer)))
                        .as("GET viewer=%s", viewer).isEqualTo("404 CMS_025");
                assertThat(outcome(perform(put(path(Scope.ORGANIZATION, orgId)), viewer, body(true, 0))))
                        .as("PUT viewer=%s", viewer).isEqualTo("404 CMS_025");
            }
            assertThat(rowCount()).isZero();
        }

        @Test
        @DisplayName("論理削除済みのチーム・組織は、その ADMIN にも部外者と同じ 404 を返す")
        void 削除済みスコープは404() throws Exception {
            em.createNativeQuery("UPDATE teams SET deleted_at = UTC_TIMESTAMP() WHERE id = :id")
                    .setParameter("id", teamId).executeUpdate();
            em.createNativeQuery("UPDATE organizations SET deleted_at = UTC_TIMESTAMP() WHERE id = :id")
                    .setParameter("id", orgId).executeUpdate();
            em.flush();

            assertThat(outcome(perform(get(path(Scope.TEAM, teamId)), teamAdminId))).isEqualTo("404 CMS_024");
            assertThat(outcome(perform(put(path(Scope.ORGANIZATION, orgId)), orgAdminId, body(true, 0))))
                    .isEqualTo("404 CMS_025");
            assertThat(rowCount()).isZero();
        }

        @Test
        @DisplayName("未認証は 401")
        void 未認証は401() throws Exception {
            MvcResult result = mockMvc.perform(get(path(Scope.TEAM, teamId))).andReturn();
            assertThat(result.getResponse().getStatus()).isEqualTo(401);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 補助
    // ═════════════════════════════════════════════════════════════════════

    private static String path(Scope scope, Long id) {
        return scope == Scope.TEAM
                ? "/api/v1/teams/" + id + "/blog/settings"
                : "/api/v1/organizations/" + id + "/blog/settings";
    }

    private Long scopeId(Scope scope) {
        return scope == Scope.TEAM ? teamId : orgId;
    }

    private Long admin(Scope scope) {
        return scope == Scope.TEAM ? teamAdminId : orgAdminId;
    }

    private static Map<String, Object> body(boolean autoApprove, int version) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("publicationAutoApprove", autoApprove);
        body.put("version", version);
        return body;
    }

    private MvcResult perform(MockHttpServletRequestBuilder request, Long viewer) throws Exception {
        return mockMvc.perform(request.with(user(viewer.toString()))).andReturn();
    }

    private MvcResult perform(MockHttpServletRequestBuilder request, Long viewer, Map<String, Object> body)
            throws Exception {
        return perform(request.contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body)), viewer);
    }

    private JsonNode data(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
    }

    /** 「ステータス」または「ステータス エラーコード」の 1 行に畳む（成功はコードなし）。 */
    private String outcome(MvcResult result) throws Exception {
        int status = result.getResponse().getStatus();
        if (status < 400) {
            return String.valueOf(status);
        }
        String body = result.getResponse().getContentAsString();
        String code = body.isBlank() ? null
                : objectMapper.readTree(body).path("error").path("code").asText(null);
        return code == null ? String.valueOf(status) : status + " " + code;
    }

    private long rowCount() {
        em.flush();
        return ((Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM blog_scope_settings WHERE team_id IN (:tids) OR organization_id IN (:oids)")
                .setParameter("tids", java.util.List.of(teamId, otherTeamId))
                .setParameter("oids", java.util.List.of(orgId, otherOrgId))
                .getSingleResult()).longValue();
    }

    private String storedFlag(Scope scope, Long id) {
        em.flush();
        em.clear();
        String column = scope == Scope.TEAM ? "team_id" : "organization_id";
        Object value = em.createNativeQuery(
                        "SELECT publication_auto_approve FROM blog_scope_settings WHERE " + column + " = :id")
                .setParameter("id", id)
                .getSingleResult();
        if (value instanceof Boolean b) {
            return b ? "1" : "0";
        }
        return String.valueOf(((Number) value).intValue());
    }

    private void scopeRole(Long userId, String role, Scope scope, Long scopeId) {
        if (scope == Scope.TEAM) {
            MembershipTestHelper.insertUserRole(em, userId, role, scopeId, null);
            MembershipTestHelper.insertMembership(em, userId, ScopeType.TEAM, scopeId, RoleKind.MEMBER);
        } else {
            MembershipTestHelper.insertUserRole(em, userId, role, null, scopeId);
            MembershipTestHelper.insertMembership(em, userId, ScopeType.ORGANIZATION, scopeId, RoleKind.MEMBER);
        }
    }

    private Long saveUser(String role) {
        UserEntity entity = UserEntity.builder().email("bss-" + role + "-" + key + "@example.com")
                .lastName("試練").firstName(role).displayName("ブログ設定 " + role).isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(entity);
        return entity.getId();
    }
}
