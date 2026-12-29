package com.mannschaft.app.admin;

import com.mannschaft.app.common.featuregate.ExtendedScopeView;
import com.mannschaft.app.admin.entity.FeedbackSubmissionEntity;
import com.mannschaft.app.admin.repository.FeedbackSubmissionRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.role.entity.PermissionGroupEntity;
import com.mannschaft.app.role.entity.UserPermissionGroupEntity;
import com.mannschaft.app.role.repository.UserPermissionGroupRepository;
import com.mannschaft.app.role.repository.PermissionGroupRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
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
 * feedbacks / dashboard / permission-groups の GET は対象スコープの ADMIN・DEPUTY_ADMIN、
 * member-permissions と権限グループの作成・更新・複製・削除・割当・外しは対象スコープの ADMIN のみ
 * （権限グループ操作は CMP-261211-1354 で ADMIN 専用化）。</p>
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
    @Autowired
    private UserPermissionGroupRepository userPermissionGroupRepository;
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
    private Long adminOnlyPermissionId;
    private Long sysAdminId;
    private Long deputyRoleId;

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
        // SYSTEM_ADMIN（チームロール・所属なし）。
        sysAdminId = insertUser("adm4-sysadmin@example.com");
        MembershipTestHelper.insertUserRole(em, sysAdminId, "SYSTEM_ADMIN", null, null);
        deputyRoleId = ((Number) em.createNativeQuery("SELECT id FROM roles WHERE name = 'DEPUTY_ADMIN'")
                .getSingleResult()).longValue();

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
            // test スキーマ（ddl-auto: create）の role_permissions には本番 V2.005 の UNIQUE (role_id, permission_id) が
            // 無いため ON DUPLICATE KEY UPDATE は効かず、先行 IT がコミットした天井行と重複行を作ってしまう
            // （→ MemberDefaultPermissionService の toMap が Duplicate key で 500）。無いときだけ入れ、既定値は UPDATE で揃える。
            em.createNativeQuery("INSERT INTO role_permissions (role_id, permission_id, is_default, created_at) "
                            + "SELECT :r, :p, 1, NOW(6) FROM DUAL WHERE NOT EXISTS "
                            + "(SELECT 1 FROM role_permissions WHERE role_id = :r AND permission_id = :p)")
                    .setParameter("r", memberRoleId).setParameter("p", pid).executeUpdate();
            em.createNativeQuery("UPDATE role_permissions SET is_default = 1 WHERE role_id = :r AND permission_id = :p")
                    .setParameter("r", memberRoleId).setParameter("p", pid).executeUpdate();
        }

        // ADMIN 専用権限（§3.7 の副規則の検証用）。
        em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                        + "VALUES ('SEND_PAID_TIMELINE', 'SEND_PAID_TIMELINE', 'TEAM', NOW(6), NOW(6)) "
                        + "ON DUPLICATE KEY UPDATE updated_at = NOW(6)").executeUpdate();
        adminOnlyPermissionId = ((Number) em.createNativeQuery(
                "SELECT id FROM permissions WHERE name = 'SEND_PAID_TIMELINE'").getSingleResult()).longValue();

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
                        .param("scopeType", "TEAM").param("scopeId", s.toString()))));
    }

    /** group の所属スコープ（entity 由来）で認可する EP。scopeId 引数を持たない。 */
    private List<Ep> groupByIdEndpoints() {
        return groupByIdEndpoints(groupAId, permissionId);
    }

    private List<Ep> groupByIdEndpoints(Long gid, Long permId) {
        return List.of(
                new Ep("PUT /admin/permission-groups/{id}", s -> h(put("/api/v1/admin/permission-groups/" + gid).header(ExtendedScopeView.HEADER_NAME, "OPEN")
                        .contentType(MediaType.APPLICATION_JSON).content(String.format(JSON_GROUP, permId)))),
                new Ep("POST /admin/permission-groups/{id}/duplicate",
                        s -> h(post("/api/v1/admin/permission-groups/" + gid + "/duplicate"))),
                new Ep("DELETE /admin/permission-groups/{id}",
                        s -> h(delete("/api/v1/admin/permission-groups/" + gid))));
    }

    /** ダッシュボードのロール変更（対象 = チームAの DEPUTY_ADMIN。ADMIN/DEPUTY_ADMIN が操作できる）。 */
    private List<Ep> dashboardRoleEndpoints() {
        return List.of(new Ep("PATCH /admin/dashboard/users/{userId}/role",
                s -> h(patch("/api/v1/admin/dashboard/users/" + deputyAId + "/role")
                        .param("scopeType", "TEAM").param("scopeId", s.toString())
                        .param("roleId", deputyRoleId.toString()))));
    }

    /**
     * ADMIN 限定（DEPUTY_ADMIN は不可）の EP。権限グループの作成・割当・外しは CMP-261211-1354 で
     * 含む権限にかかわらずスコープの ADMIN 専用になった（DEPUTY_ADMIN は 403）。
     */
    private List<Ep> adminOnlyEndpoints() {
        return List.of(
                new Ep("POST /admin/permission-groups", s -> h(post("/api/v1/admin/permission-groups")
                        .param("scopeType", "TEAM").param("scopeId", s.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(String.format(JSON_GROUP, permissionId)))),
                new Ep("PATCH /admin/permission-groups/{id}/assign/{userId}",
                        s -> h(patch("/api/v1/admin/permission-groups/" + groupAId + "/assign/" + memberAId)
                                .param("scopeType", "TEAM").param("scopeId", s.toString()))),
                new Ep("PATCH /admin/permission-groups/{id}/unassign/{userId}",
                        s -> h(patch("/api/v1/admin/permission-groups/" + groupAId + "/unassign/" + memberAId)
                                .param("scopeType", "TEAM").param("scopeId", s.toString()))),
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
    @DisplayName("AC-2: 権限なし（非メンバー・一般メンバー）は per-scope EP が403 COMMON_002（400ではない）")
    void noAuthorityIs403() throws Exception {
        List<Ep> eps = merge(adminOrDeputyEndpoints(), dashboardRoleEndpoints(), adminOnlyEndpoints());
        for (Long caller : List.of(outsiderId, memberAId)) {
            for (Ep ep : eps) {
                assertStatus(ep, caller, teamAId, 403, "COMMON_002", "caller=" + caller);
            }
        }
    }

    @Test
    @DisplayName("AC-2: 権限グループの PUT/DELETE/duplicate は、一般メンバーも非メンバー（越境）も不在と同じ404 ROLE_006")
    void groupByIdNoAuthority() throws Exception {
        for (Ep ep : groupByIdEndpoints()) {
            assertStatus(ep, memberAId, teamAId, 404, "ROLE_006", "member");
            assertStatus(ep, outsiderId, teamAId, 404, "ROLE_006", "outsider");
        }
    }

    @Test
    @DisplayName("AC-2: DEPUTY_ADMIN は ADMIN 限定の member-permissions・権限グループの作成/割当/外しで403")
    void deputyCannotUseAdminOnly() throws Exception {
        for (Ep ep : adminOnlyEndpoints()) {
            assertStatus(ep, deputyAId, teamAId, 403, "COMMON_002", "deputy");
        }
    }

    @Test
    @DisplayName("AC-2: feedbacks の respond/status は権限なしで404 ADMIN_FB_003（存在秘匿）")
    void feedbackByIdConcealed() throws Exception {
        for (Long caller : List.of(outsiderId, memberAId)) {
            for (Ep ep : feedbackByIdEndpoints()) {
                assertStatus(ep, caller, teamAId, 404, "ADMIN_FB_003", "caller=" + caller);
            }
        }
    }

    // ── AC-3 ──

    @Test
    @DisplayName("AC-3: 他テナントADMINが自テナント外のスコープIDを指定すると403（entity由来scopeは404）")
    void crossTenantAdminIsRejected() throws Exception {
        List<Ep> eps = merge(adminOrDeputyEndpoints(), dashboardRoleEndpoints(), adminOnlyEndpoints());
        for (Ep ep : eps) {
            assertStatus(ep, adminBId, teamAId, 403, "COMMON_002", "adminB");
        }
        for (Ep ep : groupByIdEndpoints()) {
            assertStatus(ep, adminBId, teamAId, 404, "ROLE_006", "adminB");
        }
        for (Ep ep : feedbackByIdEndpoints()) {
            assertStatus(ep, adminBId, teamAId, 404, "ADMIN_FB_003", "adminB");
        }
    }

    @Test
    @DisplayName("AC-3（存在オラクル）: 他テナントの実在グループIDと不在IDで、PUT/DELETE/duplicate の応答が status・code・message まで同一")
    void crossTenantGroupIdIsIndistinguishableFromAbsent() throws Exception {
        Long absentId = groupAId + 900_000L;
        List<Ep> real = groupByIdEndpoints(groupAId, permissionId);
        List<Ep> absent = groupByIdEndpoints(absentId, permissionId);
        for (Long caller : List.of(adminBId, outsiderId)) {
            for (int i = 0; i < real.size(); i++) {
                MvcResult r = mockMvc.perform(real.get(i).request().apply(teamAId).builder()
                        .with(authentication(auth(caller)))).andReturn();
                MvcResult a = mockMvc.perform(absent.get(i).request().apply(teamAId).builder()
                        .with(authentication(auth(caller)))).andReturn();
                String label = real.get(i).label() + " caller=" + caller;
                assertThat(a.getResponse().getStatus()).as(label + " 不在ID").isEqualTo(404);
                assertThat(r.getResponse().getStatus()).as(label).isEqualTo(a.getResponse().getStatus());
                assertThat((String) JsonPath.read(r.getResponse().getContentAsString(), "$.error.code"))
                        .as(label + " code").isEqualTo("ROLE_006")
                        .isEqualTo(JsonPath.read(a.getResponse().getContentAsString(), "$.error.code"));
                assertThat((String) JsonPath.read(r.getResponse().getContentAsString(), "$.error.message"))
                        .as(label + " message")
                        .isEqualTo(JsonPath.read(a.getResponse().getContentAsString(), "$.error.message"));
            }
        }
        assertThat(permissionGroupRepository.findById(groupAId)).as("越境 DELETE が実行されていない").isPresent();
    }

    @Test
    @DisplayName("AC-3（BOLA）: adminB が自分の scopeId=teamB を付けて teamA のグループIDで assign/unassign/PUT/DELETE しても何も変わらない")
    void bolaWithOwnScopeIdDoesNothing() throws Exception {
        userPermissionGroupRepository.save(UserPermissionGroupEntity.builder()
                .userId(memberAId).groupId(groupAId).assignedBy(adminAId).build());
        em.flush();
        em.clear();
        // assign: teamB のスコープ内に groupA は無い → 不在と同じ 404 ROLE_006
        Ep assign = new Ep("assign", s -> h(patch("/api/v1/admin/permission-groups/" + groupAId + "/assign/" + memberAId)
                .param("scopeType", "TEAM").param("scopeId", teamBId.toString())));
        assertStatus(assign, adminBId, teamBId, 404, "ROLE_006", "adminB scope=B");
        // unassign: teamB のスコープでは teamA の割当に触れない
        Ep unassign = new Ep("unassign", s -> h(patch("/api/v1/admin/permission-groups/" + groupAId + "/unassign/" + memberAId)
                .param("scopeType", "TEAM").param("scopeId", teamBId.toString())));
        mockMvc.perform(unassign.request().apply(teamBId).builder().with(authentication(auth(adminBId))));
        // PUT / DELETE: scopeId は使われず group の所属スコープで判定 → 404 ROLE_006
        for (Ep ep : groupByIdEndpoints()) {
            assertStatus(ep, adminBId, teamBId, 404, "ROLE_006", "adminB scope=B");
        }
        em.clear();
        assertThat(permissionGroupRepository.findById(groupAId)).as("グループが残っている").isPresent();
        assertThat(userPermissionGroupRepository.findByUserId(memberAId))
                .as("teamA の割当が残っている").extracting(UserPermissionGroupEntity::getGroupId)
                .contains(groupAId);
    }

    // ── AC-4 ──

    @Test
    @DisplayName("AC-4: 権限あり（ADMIN）は従来どおり2xx")
    void adminKeepsWorking() throws Exception {
        for (Ep ep : merge(adminOrDeputyEndpoints(), dashboardRoleEndpoints(), adminOnlyEndpoints(),
                feedbackByIdEndpoints())) {
            assertSuccess(ep, adminAId);
        }
        // by-id の複製・更新・削除は順序（削除が最後）で成功させる
        for (Ep ep : groupByIdEndpoints()) {
            assertSuccess(ep, adminAId);
        }
    }

    @Test
    @DisplayName("AC-4: DEPUTY_ADMIN は ADMIN/DEPUTY 共用 EP・feedback の respond/status で2xx。グループの PUT/DELETE/duplicate は403（CMP-261211-1354）")
    void deputyKeepsWorking() throws Exception {
        for (Ep ep : merge(adminOrDeputyEndpoints(), feedbackByIdEndpoints())) {
            assertSuccess(ep, deputyAId);
        }
        for (Ep ep : groupByIdEndpoints()) {
            assertStatus(ep, deputyAId, teamAId, 403, "COMMON_002", "deputy");
        }
    }

    @Test
    @DisplayName("AC-4（§3.7）: 委譲権限を含む変更も DEPUTY_ADMIN で403、ADMIN は2xx")
    void adminOnlyPermissionNeedsAdmin() throws Exception {
        for (Ep ep : groupByIdEndpoints(groupAId, adminOnlyPermissionId)) {
            if (ep.label().startsWith("PUT")) {
                assertStatus(ep, deputyAId, teamAId, 403, "COMMON_002", "deputy+ADMIN専用権限");
                assertSuccess(ep, adminAId);
            }
        }
        Ep create = new Ep("POST /admin/permission-groups(ADMIN専用)", s -> h(post("/api/v1/admin/permission-groups")
                .param("scopeType", "TEAM").param("scopeId", s.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(String.format(JSON_GROUP, adminOnlyPermissionId))));
        assertStatus(create, deputyAId, teamAId, 403, "COMMON_002", "deputy+ADMIN専用権限");
    }

    @Test
    @DisplayName("AC-4（§3.6）: SYSTEM_ADMIN（チームロール無し）は部外者と同じ扱い。per-scope EP は403、グループ by-id は404 ROLE_006")
    void systemAdminWithoutTeamRoleIsTreatedAsOutsider() throws Exception {
        for (Ep ep : merge(adminOrDeputyEndpoints(), dashboardRoleEndpoints(), adminOnlyEndpoints())) {
            assertStatus(ep, sysAdminId, teamAId, 403, "COMMON_002", "sysadmin");
        }
        for (Ep ep : groupByIdEndpoints()) {
            assertStatus(ep, sysAdminId, teamAId, 404, "ROLE_006", "sysadmin");
        }
        assertThat(permissionGroupRepository.findById(groupAId)).isPresent();
    }

    @Test
    @DisplayName("AC-2（§3.7 マスター裁可 2026-12-02）: SYSTEM_ADMIN を併有するチームADMINは member-permissions の GET/PUT・権限グループの作成/割当/外しで403 COMMON_002")
    void teamAdminWithSystemAdminCannotUseMemberPermissions() throws Exception {
        Long adminWithSysId = insertUser("adm4-admin-sys-a@example.com");
        MembershipTestHelper.insertMembership(em, adminWithSysId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminWithSysId, "ADMIN", teamAId, null);
        MembershipTestHelper.insertUserRole(em, adminWithSysId, "SYSTEM_ADMIN", null, null);
        em.flush();
        em.clear();
        for (Ep ep : adminOnlyEndpoints()) {
            assertStatus(ep, adminWithSysId, teamAId, 403, "COMMON_002", "teamADMIN+SYSTEM_ADMIN");
        }
    }

    // ── helpers ──

    private List<Ep> all() {
        return merge(adminOrDeputyEndpoints(), dashboardRoleEndpoints(), groupByIdEndpoints(), adminOnlyEndpoints(),
                feedbackByIdEndpoints());
    }

    @SafeVarargs
    private static List<Ep> merge(List<Ep>... lists) {
        return java.util.Arrays.stream(lists).flatMap(List::stream).toList();
    }

    private static MockHttpServletRequestBuilderHolder h(MockHttpServletRequestBuilder b) {
        return new MockHttpServletRequestBuilderHolder(b);
    }

    /** 状態コードと {@code error.code} を併せて固定する（400 や別エラーに化けて偶然 403 になるのを防ぐ）。 */
    private void assertStatus(Ep ep, Long caller, Long scopeId, int expected, String errorCode, String who)
            throws Exception {
        MvcResult r = mockMvc.perform(ep.request().apply(scopeId).builder().with(authentication(auth(caller))))
                .andReturn();
        assertThat(r.getResponse().getStatus()).as(ep.label() + " " + who).isEqualTo(expected);
        assertThat(errorCodeOf(r)).as(ep.label() + " " + who + " error.code").isEqualTo(errorCode);
    }

    private String errorCodeOf(MvcResult r) throws Exception {
        String body = r.getResponse().getContentAsString();
        return body.isBlank() ? null : JsonPath.read(body, "$.error.code");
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
        var emailColumns = com.mannschaft.app.support.test.MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:ciphertext, :lookup, 'ADM4', 'テスト', 'ADM4 テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("ciphertext", emailColumns.ciphertext())
                .setParameter("lookup", emailColumns.lookup())
                .executeUpdate();
        return com.mannschaft.app.support.test.MembershipTestHelper.findUserIdByEmail(em, email);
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
