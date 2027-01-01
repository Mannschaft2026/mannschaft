package com.mannschaft.app.role;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

/**
 * CMP-261004-1940（2026-12-28 マスター御裁可①）: 最後の ADMIN の自主退会・自己除名・自己降格の拒否は 409 {@code ROLE_004}
 * にそろえる（設計書の 422・403 は旧記述）。本 IT は実フィルタ・実判定（モックなし）で、チーム・組織の両方について次を固定する。
 *
 * <ul>
 *   <li>AC-1: 唯一の ADMIN が管理ダッシュボード（{@code PATCH /api/v1/admin/dashboard/users/{userId}/role}）で自分を降格すると
 *       409 ROLE_004 で、ロール値・在籍・権限グループ割当（事前に実在）は変わらない</li>
 *   <li>AC-2: 退会（{@code DELETE /me}）・自己除名・自己降格の 409 ROLE_004 でも、ロール値・在籍・割当は変わらない</li>
 *   <li>AC-3: ADMIN が 2 人なら自己除名・退会は 204。本人のロール・在籍・対象スコープの割当が終わり、本人の別スコープの割当と
 *       残る ADMIN は変わらない</li>
 *   <li>AC-4: ADMIN が 2 人なら管理ダッシュボードで自分を MEMBER へ降格でき（200）、在籍は残り、MEMBER に合わない割当
 *       （DEPUTY_ADMIN 向けグループ）だけ外れる。残る ADMIN は変わらない</li>
 * </ul>
 *
 * <p>判定の順は #6395（CMP-261225-1332）以降「部外者 → 不在 → 割当（ROLE_021）→ 規則 B（ROLE_022）→ 最後の管理者（ROLE_004）」。
 * 規則 B は自分自身の操作を対象外とし、割当の判定は操作者が ADMIN なら通るので、本 IT は「唯一の ADMIN 本人の操作」で
 * ROLE_004 に届く経路を書く（R-2 の副管理者・部外者の応答は {@code DeputyCannotRemovePeersContractIT} が固定する）。</p>
 *
 * <p>現行実装（409）を固定する回帰の試験であり、修正前から green になる（陣立て §4-1）。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261004-1940 最後の管理者の退会・除名・降格の拒否は 409 ROLE_004（チーム・組織）")
class LastAdminRejectionContractIT extends AbstractMySqlIntegrationTest {

    /** 他の IT のユーザー ID と重ならない帯。 */
    private static final AtomicLong USER_SEQ = new AtomicLong(961_004_000L);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @PersistenceContext
    private EntityManager em;

    enum Scope { TEAM, ORGANIZATION }

    /**
     * 1 スコープ分のフィクスチャ。
     *
     * @param admin2       2 人目の ADMIN（1 人のフィクスチャでは null）
     * @param member       ADMIN 以外の所属者（在籍だけ。user_roles 行なし）
     * @param otherScopeId 本人（admin）が MEMBER として在籍し、割当を持つ別スコープ
     */
    private record Fx(Scope scope, long scopeId, String base, long admin, Long admin2, long member,
                      long otherScopeId) {
        String scopeType() {
            return scope.name();
        }

        String column() {
            return scope == Scope.TEAM ? "team_id" : "organization_id";
        }
    }

    @BeforeEach
    void setUp() {
        for (String role : List.of("SYSTEM_ADMIN", "ADMIN", "DEPUTY_ADMIN", "MEMBER", "SUPPORTER", "GUEST")) {
            RoleSeedSupport.ensureCanonical(em, role);
        }
        em.flush();
    }

    /**
     * 本人（admin）は対象スコープに DEPUTY_ADMIN 向け・MEMBER 向けの割当を 1 件ずつ、別スコープに MEMBER 向けの割当を 1 件持つ。
     * 2 人目の ADMIN も対象スコープに割当を 1 件持つ。
     */
    private Fx fx(Scope scope, boolean twoAdmins) {
        long scopeId;
        long otherScopeId;
        String base;
        if (scope == Scope.TEAM) {
            String slug = newSlug("lar-t");
            scopeId = insertTeam(slug);
            base = "/api/v1/teams/" + slug;
            otherScopeId = insertTeam(newSlug("lar-t-other"));
        } else {
            String slug = newSlug("lar-o");
            scopeId = insertOrg(slug);
            base = "/api/v1/organizations/" + slug;
            otherScopeId = insertOrg(newSlug("lar-o-other"));
        }
        long admin = join(scope, scopeId, "ADMIN");
        Long admin2 = twoAdmins ? join(scope, scopeId, "ADMIN") : null;
        long member = join(scope, scopeId, null);
        // 本人の別スコープの在籍（MEMBER。所属ロールは memberships だけで表す）
        MembershipTestHelper.insertMembership(em, admin,
                scope == Scope.TEAM ? ScopeType.TEAM : ScopeType.ORGANIZATION, otherScopeId, RoleKind.MEMBER);
        assign(scope, scopeId, admin, "DEPUTY_ADMIN");
        assign(scope, scopeId, admin, "MEMBER");
        assign(scope, otherScopeId, admin, "MEMBER");
        if (admin2 != null) {
            assign(scope, scopeId, admin2, "DEPUTY_ADMIN");
        }
        em.flush();
        em.clear();
        return new Fx(scope, scopeId, base, admin, admin2, member, otherScopeId);
    }

    // =====================================================================
    // AC-1・AC-2: 唯一の ADMIN の拒否は 409 ROLE_004 で、何も変わらない
    // =====================================================================

    @Nested
    @DisplayName("AC-1・AC-2: 唯一の ADMIN 本人の退会・自己除名・自己降格は 409 ROLE_004 で、ロール値・在籍・割当は変わらない")
    class LastAdminRejected {

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("AC-1: 管理ダッシュボードで自分を DEPUTY_ADMIN・MEMBER へ降格すると 409 ROLE_004")
        void adminDashboardSelfDemote_409(Scope scope) throws Exception {
            Fx f = fx(scope, false);
            String before = snapshot(f);
            assertThat(before).as("割当を事前に実在させる").contains("pg=" + f.admin() + ":");

            for (String role : List.of("DEPUTY_ADMIN", "MEMBER")) {
                assertLastAdmin(adminDashboardChangeRole(f, f.admin(), f.admin(), role));
                assertUnchanged(f, before);
            }
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("AC-2: 自主退会（DELETE /me）は 409 ROLE_004")
        void leaveMe_409(Scope scope) throws Exception {
            Fx f = fx(scope, false);
            String before = snapshot(f);

            assertLastAdmin(leaveMe(f, f.admin()));
            assertUnchanged(f, before);
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("AC-2: 管理操作による自分の除名（DELETE /members/{自分}）は 409 ROLE_004")
        void selfRemove_409(Scope scope) throws Exception {
            Fx f = fx(scope, false);
            String before = snapshot(f);

            assertLastAdmin(removeMember(f, f.admin(), f.admin()));
            assertUnchanged(f, before);
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("AC-2: PATCH /members/{自分}/role で DEPUTY_ADMIN・MEMBER へ降格すると 409 ROLE_004")
        void selfDemote_409(Scope scope) throws Exception {
            Fx f = fx(scope, false);
            String before = snapshot(f);

            for (String role : List.of("DEPUTY_ADMIN", "MEMBER")) {
                assertLastAdmin(changeRole(f, f.admin(), f.admin(), role));
                assertUnchanged(f, before);
            }
        }
    }

    // =====================================================================
    // AC-3・AC-4: ADMIN が 2 人なら自分の操作は通る
    // =====================================================================

    @Nested
    @DisplayName("AC-3・AC-4: ADMIN が 2 人なら、自分の除名・退会・降格は成功する")
    class TwoAdminsSucceed {

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("AC-3: 自分の除名（DELETE /members/{自分}）は 204。本人のロール・在籍・対象スコープの割当が終わり、別スコープと残る ADMIN は不変")
        void selfRemove_204(Scope scope) throws Exception {
            Fx f = fx(scope, true);
            String otherBefore = otherScopeState(f);
            String admin2Before = userState(f, f.admin2());

            MvcResult result = removeMember(f, f.admin(), f.admin());
            assertThat(status(result)).as(body(result)).isEqualTo(204);
            assertDeparted(f, otherBefore, admin2Before);
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("AC-3: 自主退会（DELETE /me）は 204。本人のロール・在籍・対象スコープの割当が終わり、別スコープと残る ADMIN は不変")
        void leaveMe_204(Scope scope) throws Exception {
            Fx f = fx(scope, true);
            String otherBefore = otherScopeState(f);
            String admin2Before = userState(f, f.admin2());

            MvcResult result = leaveMe(f, f.admin());
            assertThat(status(result)).as(body(result)).isEqualTo(204);
            assertDeparted(f, otherBefore, admin2Before);
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("AC-4: 管理ダッシュボードで自分を MEMBER へ降格すると 200。在籍は残り、DEPUTY_ADMIN 向けの割当だけ外れる")
        void adminDashboardSelfDemote_200(Scope scope) throws Exception {
            Fx f = fx(scope, true);
            String admin2Before = userState(f, f.admin2());
            assertThat(groupTargets(f, f.admin())).as("事前の割当").containsExactlyInAnyOrder("DEPUTY_ADMIN", "MEMBER");

            MvcResult result = adminDashboardChangeRole(f, f.admin(), f.admin(), "MEMBER");
            assertThat(status(result)).as(body(result)).isEqualTo(200);

            assertThat(roleName(f, f.admin())).isEqualTo("MEMBER");
            assertThat(activeRoleKind(f, f.admin())).isEqualTo("MEMBER");
            assertThat(groupTargets(f, f.admin())).as("MEMBER に合わない割当だけ外れる").containsExactly("MEMBER");
            assertThat(userState(f, f.admin2())).as("残る ADMIN は不変").isEqualTo(admin2Before);
            assertThat(roleName(f, f.admin2())).isEqualTo("ADMIN");
        }
    }

    // =====================================================================
    // 検査
    // =====================================================================

    /** 409・ROLE_004・message のある本文（FE が理由を出すときの入力）。 */
    private void assertLastAdmin(MvcResult result) throws Exception {
        String body = body(result);
        assertThat(status(result)).as(body).isEqualTo(409);
        JsonNode error = objectMapper.readTree(body).get("error");
        assertThat(error).as(body).isNotNull();
        assertThat(error.get("code").asText()).as(body).isEqualTo("ROLE_004");
        assertThat(error.hasNonNull("message") ? error.get("message").asText() : "").as(body).isNotBlank();
    }

    private void assertUnchanged(Fx f, String before) {
        assertThat(snapshot(f)).isEqualTo(before);
        assertThat(roleName(f, f.admin())).isEqualTo("ADMIN");
        assertThat(activeRoleKind(f, f.admin())).isEqualTo("MEMBER");
        assertThat(groupTargets(f, f.admin())).containsExactlyInAnyOrder("DEPUTY_ADMIN", "MEMBER");
    }

    private void assertDeparted(Fx f, String otherBefore, String admin2Before) {
        assertThat(roleName(f, f.admin())).as("本人のロール行").isNull();
        assertThat(activeRoleKind(f, f.admin())).as("本人の在籍").isNull();
        assertThat(groupTargets(f, f.admin())).as("本人の対象スコープの割当").isEmpty();
        assertThat(otherScopeState(f)).as("本人の別スコープの在籍・ロール・割当").isEqualTo(otherBefore);
        assertThat(otherBefore).as("別スコープの割当は事前に実在").contains("pg=");
        assertThat(userState(f, f.admin2())).as("残る ADMIN は不変").isEqualTo(admin2Before);
        assertThat(roleName(f, f.admin2())).isEqualTo("ADMIN");
        assertThat(activeRoleKind(f, f.admin2())).isEqualTo("MEMBER");
    }

    // =====================================================================
    // フィクスチャ
    // =====================================================================

    private long newUser() {
        long id = USER_SEQ.incrementAndGet();
        MembershipTestHelper.insertActiveUser(em, id);
        return id;
    }

    /** 在籍（MEMBER 区分）＋権限ロール（null なら user_roles 行なし）。 */
    private long join(Scope scope, long scopeId, String roleName) {
        long id = newUser();
        MembershipTestHelper.insertMembership(em, id,
                scope == Scope.TEAM ? ScopeType.TEAM : ScopeType.ORGANIZATION, scopeId, RoleKind.MEMBER);
        if (roleName != null) {
            MembershipTestHelper.insertUserRole(em, id, roleName,
                    scope == Scope.TEAM ? scopeId : null, scope == Scope.ORGANIZATION ? scopeId : null);
        }
        return id;
    }

    private void assign(Scope scope, long scopeId, long userId, String targetRole) {
        MembershipTestHelper.assignPermissionGroup(em, userId,
                scope == Scope.TEAM ? scopeId : null, scope == Scope.ORGANIZATION ? scopeId : null,
                targetRole, "IT1940_PERM");
    }

    private static String newSlug(String prefix) {
        return prefix + "-" + System.nanoTime();
    }

    private long insertTeam(String slug) {
        em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                        + "lifecycle_status, created_at, updated_at) "
                        + "VALUES (:name, 'PUBLIC', 1, 0, 0, :slug, 'ACTIVE', NOW(), NOW())")
                .setParameter("name", "最後の管理者 " + slug)
                .setParameter("slug", slug)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }

    private long insertOrg(String slug) {
        em.createNativeQuery("INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                        + "supporter_enabled, version, slug, lifecycle_status, "
                        + "team_application_enabled, team_groups_enabled, team_application_group_mode, "
                        + "created_at, updated_at) "
                        + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, :slug, 'ACTIVE', 0, 0, 'OFF', NOW(), NOW())")
                .setParameter("name", "最後の管理者 " + slug)
                .setParameter("slug", slug)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }

    // =====================================================================
    // DB の観測
    // =====================================================================

    private long roleId(String name) {
        return ((Number) em.createNativeQuery("SELECT id FROM roles WHERE name = :n")
                .setParameter("n", name).getSingleResult()).longValue();
    }

    private String roleName(Fx f, long userId) {
        em.flush();
        em.clear();
        List<?> rows = em.createNativeQuery("SELECT r.name FROM user_roles ur JOIN roles r ON r.id = ur.role_id "
                        + "WHERE ur.user_id = :u AND ur." + f.column() + " = :s")
                .setParameter("u", userId).setParameter("s", f.scopeId()).getResultList();
        return rows.isEmpty() ? null : (String) rows.get(0);
    }

    private String activeRoleKind(Fx f, long userId) {
        em.flush();
        em.clear();
        List<?> rows = em.createNativeQuery("SELECT role_kind FROM memberships WHERE user_id = :u "
                        + "AND scope_type = :t AND scope_id = :s AND left_at IS NULL")
                .setParameter("u", userId).setParameter("t", f.scopeType()).setParameter("s", f.scopeId())
                .getResultList();
        return rows.isEmpty() ? null : String.valueOf(rows.get(0));
    }

    /** 本人が対象スコープで持つ割当のグループの target_role。 */
    private List<String> groupTargets(Fx f, long userId) {
        em.flush();
        em.clear();
        List<String> targets = new ArrayList<>();
        for (Object row : em.createNativeQuery("SELECT g.target_role FROM user_permission_groups upg "
                        + "JOIN permission_groups g ON g.id = upg.group_id WHERE upg.user_id = :u AND g."
                        + f.column() + " = :s")
                .setParameter("u", userId).setParameter("s", f.scopeId()).getResultList()) {
            targets.add(String.valueOf(row));
        }
        return targets;
    }

    /** スコープの user_roles・在籍・権限グループ割当の全状態。 */
    private String snapshot(Fx f) {
        return scopeState(f, f.scopeId());
    }

    /** 本人の別スコープの全状態。 */
    private String otherScopeState(Fx f) {
        return scopeState(f, f.otherScopeId());
    }

    private String scopeState(Fx f, long scopeId) {
        em.flush();
        em.clear();
        List<String> parts = new ArrayList<>();
        for (Object row : em.createNativeQuery("SELECT CONCAT(ur.user_id, ':', ur.role_id) FROM user_roles ur WHERE ur."
                        + f.column() + " = :s ORDER BY ur.user_id")
                .setParameter("s", scopeId).getResultList()) {
            parts.add("ur=" + row);
        }
        for (Object row : em.createNativeQuery("SELECT CONCAT(m.id, ':', m.user_id, ':', m.role_kind, ':', "
                        + "COALESCE(m.left_at, '-')) FROM memberships m WHERE m.scope_type = :t AND m.scope_id = :s "
                        + "ORDER BY m.id")
                .setParameter("t", f.scopeType()).setParameter("s", scopeId).getResultList()) {
            parts.add("m=" + row);
        }
        for (Object row : em.createNativeQuery("SELECT CONCAT(upg.user_id, ':', upg.group_id) FROM user_permission_groups upg "
                        + "JOIN permission_groups g ON g.id = upg.group_id WHERE g." + f.column() + " = :s "
                        + "ORDER BY upg.user_id, upg.group_id")
                .setParameter("s", scopeId).getResultList()) {
            parts.add("pg=" + row);
        }
        return String.join(",", parts);
    }

    /** 1 人分の対象スコープの状態（ロール・在籍・割当）。 */
    private String userState(Fx f, long userId) {
        String state = snapshot(f);
        List<String> mine = new ArrayList<>();
        for (String part : state.split(",")) {
            String[] kv = part.split("=", 2);
            if (kv.length < 2) {
                continue;
            }
            String[] fields = kv[1].split(":");
            // ur=user:role / m=id:user:kind:left / pg=user:group
            String owner = "m".equals(kv[0]) ? fields[1] : fields[0];
            if (owner.equals(String.valueOf(userId))) {
                mine.add(part);
            }
        }
        return String.join(",", mine);
    }

    // =====================================================================
    // HTTP
    // =====================================================================

    private MvcResult call(MockHttpServletRequestBuilder request, long actor) throws Exception {
        return mockMvc.perform(request.with(user(String.valueOf(actor)))).andReturn();
    }

    private MvcResult leaveMe(Fx f, long actor) throws Exception {
        return call(delete(f.base() + "/me"), actor);
    }

    private MvcResult removeMember(Fx f, long actor, long target) throws Exception {
        return call(delete(f.base() + "/members/{u}", target), actor);
    }

    private MvcResult changeRole(Fx f, long actor, long target, String role) throws Exception {
        return call(patch(f.base() + "/members/{u}/role", target).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("roleId", roleId(role)))), actor);
    }

    private MvcResult adminDashboardChangeRole(Fx f, long actor, long target, String role) throws Exception {
        return call(patch("/api/v1/admin/dashboard/users/{u}/role", target)
                .param("scopeType", f.scopeType())
                .param("scopeId", String.valueOf(f.scopeId()))
                .param("roleId", String.valueOf(roleId(role))), actor);
    }

    private static int status(MvcResult result) {
        return result.getResponse().getStatus();
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString();
    }
}
