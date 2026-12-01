package com.mannschaft.app.admin;

import com.mannschaft.app.admin.entity.FeedbackSubmissionEntity;
import com.mannschaft.app.admin.repository.FeedbackSubmissionRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.role.entity.PermissionGroupEntity;
import com.mannschaft.app.role.repository.PermissionGroupRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261121-2126 — 管理系 4 系統（AdminFeedback・AdminDashboard・AdminPermissionGroup・
 * AdminMemberPermission）の認可を、<b>実 Security フィルタ</b>と実 MySQL を通して 3 区分＋未認証で保証する。
 *
 * <p>最低ロール（判断の正本: docs/security/03_role_authority_model.md §3.7）:
 * feedbacks / dashboard / permission-groups は対象スコープの ADMIN・DEPUTY_ADMIN、
 * member-permissions は対象スコープの ADMIN のみ。</p>
 *
 * <ul>
 *   <li>AC-2: 権限なし（非メンバー・一般メンバー）は 403（400 ではない）。respond/status は存在秘匿の 404</li>
 *   <li>AC-3: 他テナント ADMIN が自テナント外のスコープ ID を指定しても 403（respond/status は 404）</li>
 *   <li>AC-4: 権限ありは従来どおり 2xx</li>
 *   <li>AC-5: 未認証は 401</li>
 * </ul>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("admin 管理系4系統 認可契約テスト（CMP-261121-2126）")
class AdminScopeControllersAuthzContractIT extends AbstractMySqlIntegrationTest {

    private static final String JSON_GROUP = "{\"name\":\"G\",\"targetRole\":\"DEPUTY_ADMIN\",\"permissionIds\":[%d]}";
    private static final String JSON_MEMBER_PERMS = "{\"permissions\":["
            + "{\"name\":\"MANAGE_SCHEDULES\",\"enabled\":true},"
            + "{\"name\":\"MANAGE_FILES\",\"enabled\":false},"
            + "{\"name\":\"MANAGE_POSTS\",\"enabled\":false}]}";
    private static final String JSON_FB_STATUS = "{\"status\":\"IN_PROGRESS\"}";
    private static final String JSON_FB_RESPOND = "{\"adminResponse\":\"確認しました\"}";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private FeedbackSubmissionRepository feedbackRepository;
    @Autowired
    private PermissionGroupRepository permissionGroupRepository;
    @PersistenceContext
    private EntityManager em;

    private Long teamAId;
    private Long teamBId;
    private Long adminAId;
    private Long deputyAId;
    private Long adminBId;
    private Long memberAId;
    private Long outsiderId;
    private Long groupAId;
    private Long feedbackAId;
    private Long permissionId;

    /** 1 エンドポイントの定義。{@code request} は対象スコープ ID を受けてリクエストを組む。 */
    private record Ep(String label, Function<Long, MockHttpServletRequestBuilderHolder> request) {
    }

    /** 型推論の都合で包む薄いホルダ。 */
    private record MockHttpServletRequestBuilderHolder(MockHttpServletRequestBuilder builder) {
    }

    @BeforeEach
    void setUp() {
        teamAId = insertTeam("ADM4 チームA");
        teamBId = insertTeam("ADM4 チームB");
        adminAId = insertUser("adm4-admin-a@example.com");
        deputyAId = insertUser("adm4-deputy-a@example.com");
        adminBId = insertUser("adm4-admin-b@example.com");
        memberAId = insertUser("adm4-member-a@example.com");
        outsiderId = insertUser("adm4-outsider@example.com");

        MembershipTestHelper.insertMembership(em, adminAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminAId, "ADMIN", teamAId, null);
        MembershipTestHelper.insertMembership(em, deputyAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, deputyAId, "DEPUTY_ADMIN", teamAId, null);
        MembershipTestHelper.insertMembership(em, adminBId, ScopeType.TEAM, teamBId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminBId, "ADMIN", teamBId, null);
        MembershipTestHelper.insertMembership(em, memberAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);

        // member-permissions の 2xx 検証用に MEMBER ロールと既定3権限の天井を用意する（test profile は Flyway 無効）。
        RoleSeedSupport.ensureCanonical(em, "MEMBER");
        Long memberRoleId = ((Number) em.createNativeQuery("SELECT id FROM roles WHERE name = 'MEMBER'")
                .getSingleResult()).longValue();
        for (String name : List.of("MANAGE_SCHEDULES", "MANAGE_FILES", "MANAGE_POSTS")) {
            em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                            + "VALUES (:n, :n, 'TEAM', NOW(6), NOW(6)) ON DUPLICATE KEY UPDATE updated_at = NOW(6)")
                    .setParameter("n", name).executeUpdate();
            Long pid = ((Number) em.createNativeQuery("SELECT id FROM permissions WHERE name = :n")
                    .setParameter("n", name).getSingleResult()).longValue();
            permissionId = pid;
            em.createNativeQuery("INSERT INTO role_permissions (role_id, permission_id, is_default, created_at) "
                            + "VALUES (:r, :p, 1, NOW(6)) ON DUPLICATE KEY UPDATE is_default = 1")
                    .setParameter("r", memberRoleId).setParameter("p", pid).executeUpdate();
        }

        feedbackAId = feedbackRepository.save(FeedbackSubmissionEntity.builder()
                .scopeType("TEAM").scopeId(teamAId).category("REQUEST").title("ADM4 要望A")
                .body("本文").submittedBy(memberAId).status(FeedbackStatus.OPEN).build()).getId();
        groupAId = permissionGroupRepository.save(PermissionGroupEntity.builder()
                .teamId(teamAId).name("ADM4 グループA")
                .targetRole(PermissionGroupEntity.TargetRole.MEMBER)
                .createdBy(adminAId).build()).getId();
        em.flush();
        em.clear();
    }

    // ── エンドポイント表（scopeId 指定 = per-scope、id 指定 = entity 由来 scope） ──

    /** 宣言された scope（scopeType=TEAM&scopeId=）で認可する EP のうち、ADMIN/DEPUTY_ADMIN で通るもの。 */
    private List<Ep> adminOrDeputyEndpoints() {
        return List.of(
                new Ep("GET /admin/feedbacks", s -> h(get("/api/v1/admin/feedbacks")
                        .param("scopeType", "TEAM").param("scopeId", s.toString()))),
                new Ep("GET /admin/dashboard", s -> h(get("/api/v1/admin/dashboard")
                        .param("scopeType", "TEAM").param("scopeId", s.toString()))),
                new Ep("GET /admin/dashboard/users", s -> h(get("/api/v1/admin/dashboard/users")
                        .param("scopeType", "TEAM").param("scopeId", s.toString()))),
                new Ep("GET /admin/permission-groups", s -> h(get("/api/v1/admin/permission-groups")
                        .param("scopeType", "TEAM").param("scopeId", s.toString()))),
                new Ep("POST /admin/permission-groups", s -> h(post("/api/v1/admin/permission-groups")
                        .param("scopeType", "TEAM").param("scopeId", s.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(String.format(JSON_GROUP, permissionId)))),
                new Ep("PATCH /admin/permission-groups/{id}/assign/{userId}",
                        s -> h(patch("/api/v1/admin/permission-groups/" + groupAId + "/assign/" + memberAId)
                                .param("scopeType", "TEAM").param("scopeId", s.toString()))),
                new Ep("PATCH /admin/permission-groups/{id}/unassign/{userId}",
                        s -> h(patch("/api/v1/admin/permission-groups/" + groupAId + "/unassign/" + memberAId)
                                .param("scopeType", "TEAM").param("scopeId", s.toString()))));
    }

    /** group の所属スコープ（entity 由来）で認可する EP。scopeId 引数を持たない。 */
    private List<Ep> groupByIdEndpoints() {
        return List.of(
                new Ep("PUT /admin/permission-groups/{id}", s -> h(put("/api/v1/admin/permission-groups/" + groupAId)
                        .contentType(MediaType.APPLICATION_JSON).content(String.format(JSON_GROUP, permissionId)))),
                new Ep("POST /admin/permission-groups/{id}/duplicate",
                        s -> h(post("/api/v1/admin/permission-groups/" + groupAId + "/duplicate"))),
                new Ep("DELETE /admin/permission-groups/{id}",
                        s -> h(delete("/api/v1/admin/permission-groups/" + groupAId))));
    }

    /** ADMIN 限定（DEPUTY_ADMIN は不可）の EP。 */
    private List<Ep> adminOnlyEndpoints() {
        return List.of(
                new Ep("GET /admin/member-permissions", s -> h(get("/api/v1/admin/member-permissions")
                        .param("scopeType", "TEAM").param("scopeId", s.toString()))),
                new Ep("PUT /admin/member-permissions", s -> h(put("/api/v1/admin/member-permissions")
                        .param("scopeType", "TEAM").param("scopeId", s.toString())
                        .contentType(MediaType.APPLICATION_JSON).content(JSON_MEMBER_PERMS))));
    }

    /** 存在秘匿（404）で守る entity 由来 scope の EP。 */
    private List<Ep> feedbackByIdEndpoints() {
        return List.of(
                new Ep("PATCH /admin/feedbacks/{id}/respond", s -> h(patch("/api/v1/admin/feedbacks/" + feedbackAId + "/respond")
                        .contentType(MediaType.APPLICATION_JSON).content(JSON_FB_RESPOND))),
                new Ep("PATCH /admin/feedbacks/{id}/status", s -> h(patch("/api/v1/admin/feedbacks/" + feedbackAId + "/status")
                        .contentType(MediaType.APPLICATION_JSON).content(JSON_FB_STATUS))));
    }

    // ── AC-5 ──

    @Test
    @DisplayName("AC-5: 全エンドポイントで未認証は401")
    void unauthenticatedIs401() throws Exception {
        for (Ep ep : all()) {
            int status = mockMvc.perform(ep.request().apply(teamAId).builder()).andReturn().getResponse().getStatus();
            assertThat(status).as(ep.label()).isEqualTo(401);
        }
    }

    // ── AC-2 ──

    @Test
    @DisplayName("AC-2: 権限なし（非メンバー・一般メンバー）は per-scope EP が403（400ではない）")
    void noAuthorityIs403() throws Exception {
        List<Ep> eps = merge(adminOrDeputyEndpoints(), groupByIdEndpoints(), adminOnlyEndpoints());
        for (Long caller : List.of(outsiderId, memberAId)) {
            for (Ep ep : eps) {
                assertStatus(ep, caller, teamAId, 403, "caller=" + caller);
            }
        }
    }

    @Test
    @DisplayName("AC-2: DEPUTY_ADMIN は ADMIN 限定の member-permissions で403")
    void deputyCannotUseAdminOnly() throws Exception {
        for (Ep ep : adminOnlyEndpoints()) {
            assertStatus(ep, deputyAId, teamAId, 403, "deputy");
        }
    }

    @Test
    @DisplayName("AC-2: feedbacks の respond/status は権限なしで404（存在秘匿）")
    void feedbackByIdConcealed() throws Exception {
        for (Long caller : List.of(outsiderId, memberAId)) {
            for (Ep ep : feedbackByIdEndpoints()) {
                assertStatus(ep, caller, teamAId, 404, "caller=" + caller);
            }
        }
    }

    // ── AC-3 ──

    @Test
    @DisplayName("AC-3: 他テナントADMINが自テナント外のスコープIDを指定すると403（entity由来scopeは404）")
    void crossTenantAdminIsRejected() throws Exception {
        List<Ep> eps = merge(adminOrDeputyEndpoints(), groupByIdEndpoints(), adminOnlyEndpoints());
        for (Ep ep : eps) {
            assertStatus(ep, adminBId, teamAId, 403, "adminB");
        }
        for (Ep ep : feedbackByIdEndpoints()) {
            assertStatus(ep, adminBId, teamAId, 404, "adminB");
        }
    }

    // ── AC-4 ──

    @Test
    @DisplayName("AC-4: 権限あり（ADMIN）は従来どおり2xx")
    void adminKeepsWorking() throws Exception {
        for (Ep ep : merge(adminOrDeputyEndpoints(), adminOnlyEndpoints(), feedbackByIdEndpoints())) {
            assertSuccess(ep, adminAId);
        }
        // by-id の複製・更新・削除は順序（削除が最後）で成功させる
        for (Ep ep : groupByIdEndpoints()) {
            assertSuccess(ep, adminAId);
        }
    }

    @Test
    @DisplayName("AC-4: DEPUTY_ADMIN は ADMIN/DEPUTY 共用 EP で従来どおり2xx")
    void deputyKeepsWorking() throws Exception {
        for (Ep ep : adminOrDeputyEndpoints()) {
            assertSuccess(ep, deputyAId);
        }
    }

    // ── helpers ──

    private List<Ep> all() {
        return merge(adminOrDeputyEndpoints(), groupByIdEndpoints(), adminOnlyEndpoints(), feedbackByIdEndpoints());
    }

    @SafeVarargs
    private static List<Ep> merge(List<Ep>... lists) {
        return java.util.Arrays.stream(lists).flatMap(List::stream).toList();
    }

    private static MockHttpServletRequestBuilderHolder h(MockHttpServletRequestBuilder b) {
        return new MockHttpServletRequestBuilderHolder(b);
    }

    private void assertStatus(Ep ep, Long caller, Long scopeId, int expected, String who) throws Exception {
        int status = mockMvc.perform(ep.request().apply(scopeId).builder().with(authentication(auth(caller))))
                .andReturn().getResponse().getStatus();
        assertThat(status).as(ep.label() + " " + who).isEqualTo(expected);
    }

    private void assertSuccess(Ep ep, Long caller) throws Exception {
        int status = mockMvc.perform(ep.request().apply(teamAId).builder().with(authentication(auth(caller))))
                .andReturn().getResponse().getStatus();
        assertThat(status).as(ep.label()).isBetween(200, 299);
    }

    private static UsernamePasswordAuthenticationToken auth(Long userId) {
        return new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of());
    }

    private Long insertUser(String email) {
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, 'ADM4', 'テスト', 'ADM4 テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", email)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM users WHERE email = :email")
                .setParameter("email", email)
                .getSingleResult()).longValue();
    }

    private Long insertTeam(String name) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }
}
