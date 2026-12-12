package com.mannschaft.app.role;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * ロール変更（{@code RoleService#changeRole}）の変更先ロールを許可リストに限る回帰テスト（CMP-261212-2146）。
 *
 * <p>F01.2 03「ロール変更フロー」手順 3: 変更先は ADMIN・DEPUTY_ADMIN・MEMBER・SUPPORTER・GUEST だけ
 * （ADMIN への昇格は従来どおり当該スコープの ADMIN 限定）。SYSTEM_ADMIN やその他の登録外ロールを指定すると、
 * 3 つの入口（チーム・組織・管理ダッシュボード）とも 404 ROLE_001 で拒否し、user_roles・memberships・
 * 有効ロールは何も変わらない。権限のない利用者・他テナントの管理者には、許可リストの判定より前に従来の
 * 403 COMMON_002 を返す（変更先ロールの可否を教えない）。</p>
 *
 * <p>修正前は DEPUTY_ADMIN でも部員や自分を「スコープ付き SYSTEM_ADMIN」（team_id / organization_id が非 NULL の
 * SYSTEM_ADMIN 行）にでき、そのスコープで {@code hasRoleOrAbove(ADMIN)} が真になっていた。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("ロール変更の変更先ロール許可リスト（スコープ付き SYSTEM_ADMIN を作らない）")
class RoleChangeTargetRoleAllowListIT extends AbstractMySqlIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private AccessControlService accessControlService;
    @PersistenceContext private EntityManager em;

    private Long teamId;
    private String teamSlug;
    private Long otherTeamId;
    private Long orgId;
    private String orgSlug;

    private Long teamAdmin;
    private Long teamAdmin2;
    private Long teamDeputy;
    private Long teamMember;
    private Long teamMember2;
    private Long otherTeamAdmin;
    private Long orgAdmin;
    private Long orgDeputy;
    private Long orgMember;
    private Long otherOrgAdmin;

    @BeforeEach
    void setUp() {
        teamId = insertScope("teams", "RCA チーム");
        teamSlug = slugOf("teams", teamId);
        otherTeamId = insertScope("teams", "RCA 他チーム");
        orgId = insertScope("organizations", "RCA 組織");
        orgSlug = slugOf("organizations", orgId);
        Long otherOrgId = insertScope("organizations", "RCA 他組織");

        teamAdmin = seed("rca-t-admin@example.com", ScopeType.TEAM, teamId, "ADMIN");
        teamAdmin2 = seed("rca-t-admin2@example.com", ScopeType.TEAM, teamId, "ADMIN");
        teamDeputy = seed("rca-t-deputy@example.com", ScopeType.TEAM, teamId, "DEPUTY_ADMIN");
        teamMember = seed("rca-t-member@example.com", ScopeType.TEAM, teamId, "MEMBER");
        teamMember2 = seed("rca-t-member2@example.com", ScopeType.TEAM, teamId, "MEMBER");
        otherTeamAdmin = seed("rca-t-other@example.com", ScopeType.TEAM, otherTeamId, "ADMIN");
        orgAdmin = seed("rca-o-admin@example.com", ScopeType.ORGANIZATION, orgId, "ADMIN");
        orgDeputy = seed("rca-o-deputy@example.com", ScopeType.ORGANIZATION, orgId, "DEPUTY_ADMIN");
        orgMember = seed("rca-o-member@example.com", ScopeType.ORGANIZATION, orgId, "MEMBER");
        otherOrgAdmin = seed("rca-o-other@example.com", ScopeType.ORGANIZATION, otherOrgId, "ADMIN");
        // 変更先に使う roles 行を正準の priority で用意する（テスト環境の roles は空から冪等 seed される）
        for (String name : List.of("SYSTEM_ADMIN", "ADMIN", "DEPUTY_ADMIN", "MEMBER", "SUPPORTER", "GUEST")) {
            RoleSeedSupport.ensureCanonical(em, name);
        }
        em.flush();
        em.clear();
    }

    // ---------------------------------------------------------------- チーム経路

    @Test
    @DisplayName("チーム: 副部長が部員を SYSTEM_ADMIN にすると 404 ROLE_001 で何も変わらない")
    void team_deputy_member_to_system_admin_rejected() throws Exception {
        assertRejected(teamDeputy, teamUrl(teamMember), "SYSTEM_ADMIN", teamMember, ScopeType.TEAM, teamId);
    }

    @Test
    @DisplayName("チーム: 副部長が自分を SYSTEM_ADMIN にすると 404 ROLE_001 で何も変わらない")
    void team_deputy_self_to_system_admin_rejected() throws Exception {
        assertRejected(teamDeputy, teamUrl(teamDeputy), "SYSTEM_ADMIN", teamDeputy, ScopeType.TEAM, teamId);
    }

    @Test
    @DisplayName("チーム: 部長が部員を SYSTEM_ADMIN にすると 404 ROLE_001 で何も変わらない")
    void team_admin_member_to_system_admin_rejected() throws Exception {
        assertRejected(teamAdmin, teamUrl(teamMember), "SYSTEM_ADMIN", teamMember, ScopeType.TEAM, teamId);
    }

    @Test
    @DisplayName("チーム: 部長（ADMIN 2 人）が自分を SYSTEM_ADMIN にすると 404 ROLE_001 で何も変わらない")
    void team_admin_self_to_system_admin_rejected() throws Exception {
        assertRejected(teamAdmin, teamUrl(teamAdmin), "SYSTEM_ADMIN", teamAdmin, ScopeType.TEAM, teamId);
    }

    @ParameterizedTest
    @ValueSource(strings = {"OWNER", "SUPER_ADMIN", "ADMINISTRATOR"})
    @DisplayName("チーム: 部長が登録外の並行ロール（ADMIN に似た別名を含む）を指定すると 404 ROLE_001")
    void team_admin_unknown_parallel_role_rejected(String name) throws Exception {
        insertParallelRole(name);
        assertRejected(teamAdmin, teamUrl(teamMember), name, teamMember, ScopeType.TEAM, teamId);
    }

    @Test
    @DisplayName("チーム: 部長は部員を ADMIN にできる（許可リスト内・従来どおり）")
    void team_admin_member_to_admin_ok() throws Exception {
        setAuth(teamAdmin);
        perform(teamUrl(teamMember), "ADMIN").andExpect(status().isOk());
        assertThat(roleOf(teamMember, "team_id", teamId)).isEqualTo("ADMIN");
        assertThat(accessControlService.resolveEffectiveRoleName(teamMember, teamId, "TEAM")).isEqualTo("ADMIN");
    }

    @Test
    @DisplayName("チーム: 副部長は部員を DEPUTY_ADMIN・MEMBER にできる（許可リスト内・従来どおり）")
    void team_deputy_member_to_deputy_and_member_ok() throws Exception {
        setAuth(teamDeputy);
        perform(teamUrl(teamMember), "DEPUTY_ADMIN").andExpect(status().isOk());
        assertThat(accessControlService.resolveEffectiveRoleName(teamMember, teamId, "TEAM"))
                .isEqualTo("DEPUTY_ADMIN");
        perform(teamUrl(teamMember), "MEMBER").andExpect(status().isOk());
        assertThat(accessControlService.resolveEffectiveRoleName(teamMember, teamId, "TEAM")).isEqualTo("MEMBER");
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUPPORTER", "GUEST"})
    @DisplayName("チーム: 副部長は部員を SUPPORTER・GUEST にできる（許可リスト内。公開チーム）")
    void team_deputy_member_to_supporter_or_guest_ok(String roleName) throws Exception {
        setAuth(teamDeputy);
        perform(teamUrl(teamMember), roleName).andExpect(status().isOk());
        assertThat(accessControlService.hasRoleOrAbove(teamMember, teamId, "TEAM", "ADMIN")).isFalse();
    }

    @Test
    @DisplayName("チーム: 権限のない部員が SYSTEM_ADMIN を指定すると従来の 403 COMMON_002（許可リストの判定を見せない）")
    void team_member_without_permission_forbidden() throws Exception {
        String before = snapshot(teamMember2, ScopeType.TEAM, teamId);
        setAuth(teamMember);
        perform(teamUrl(teamMember2), "SYSTEM_ADMIN")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        assertThat(snapshot(teamMember2, ScopeType.TEAM, teamId)).isEqualTo(before);
    }

    @Test
    @DisplayName("チーム: 他チームの部長が SYSTEM_ADMIN を指定すると従来の 403 COMMON_002")
    void team_other_tenant_admin_forbidden() throws Exception {
        String before = snapshot(teamMember, ScopeType.TEAM, teamId);
        setAuth(otherTeamAdmin);
        perform(teamUrl(teamMember), "SYSTEM_ADMIN")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        assertThat(snapshot(teamMember, ScopeType.TEAM, teamId)).isEqualTo(before);
    }

    // ---------------------------------------------------------------- 組織経路

    @Test
    @DisplayName("組織: 副管理者が部員を SYSTEM_ADMIN にすると 404 ROLE_001 で何も変わらない")
    void org_deputy_member_to_system_admin_rejected() throws Exception {
        assertRejected(orgDeputy, orgUrl(orgMember), "SYSTEM_ADMIN", orgMember, ScopeType.ORGANIZATION, orgId);
    }

    @Test
    @DisplayName("組織: 副管理者が自分を SYSTEM_ADMIN にすると 404 ROLE_001 で何も変わらない")
    void org_deputy_self_to_system_admin_rejected() throws Exception {
        assertRejected(orgDeputy, orgUrl(orgDeputy), "SYSTEM_ADMIN", orgDeputy, ScopeType.ORGANIZATION, orgId);
    }

    @Test
    @DisplayName("組織: 管理者が部員を SYSTEM_ADMIN にすると 404 ROLE_001 で何も変わらない")
    void org_admin_member_to_system_admin_rejected() throws Exception {
        assertRejected(orgAdmin, orgUrl(orgMember), "SYSTEM_ADMIN", orgMember, ScopeType.ORGANIZATION, orgId);
    }

    @Test
    @DisplayName("組織: 管理者は部員を ADMIN・DEPUTY_ADMIN・MEMBER にできる（許可リスト内・従来どおり）")
    void org_admin_allowed_roles_ok() throws Exception {
        setAuth(orgAdmin);
        perform(orgUrl(orgMember), "DEPUTY_ADMIN").andExpect(status().isOk());
        assertThat(accessControlService.resolveEffectiveRoleName(orgMember, orgId, "ORGANIZATION"))
                .isEqualTo("DEPUTY_ADMIN");
        perform(orgUrl(orgMember), "MEMBER").andExpect(status().isOk());
        assertThat(accessControlService.resolveEffectiveRoleName(orgMember, orgId, "ORGANIZATION"))
                .isEqualTo("MEMBER");
        perform(orgUrl(orgMember), "ADMIN").andExpect(status().isOk());
        assertThat(accessControlService.resolveEffectiveRoleName(orgMember, orgId, "ORGANIZATION"))
                .isEqualTo("ADMIN");
    }

    @Test
    @DisplayName("組織: 他組織の管理者が SYSTEM_ADMIN を指定すると従来の 403 COMMON_002")
    void org_other_tenant_admin_forbidden() throws Exception {
        String before = snapshot(orgMember, ScopeType.ORGANIZATION, orgId);
        setAuth(otherOrgAdmin);
        perform(orgUrl(orgMember), "SYSTEM_ADMIN")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        assertThat(snapshot(orgMember, ScopeType.ORGANIZATION, orgId)).isEqualTo(before);
    }

    // ---------------------------------------------------------------- 管理ダッシュボード経路

    @Test
    @DisplayName("ダッシュボード: 副部長が部員を SYSTEM_ADMIN にすると 404 ROLE_001 で何も変わらない")
    void dashboard_team_deputy_to_system_admin_rejected() throws Exception {
        String before = snapshot(teamMember, ScopeType.TEAM, teamId);
        setAuth(teamDeputy);
        dashboard(teamMember, "TEAM", teamId, "SYSTEM_ADMIN")
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("ROLE_001"));
        assertUnchanged(teamMember, ScopeType.TEAM, teamId, before);
    }

    @Test
    @DisplayName("ダッシュボード: 組織管理者が自分を SYSTEM_ADMIN にすると 404 ROLE_001 で何も変わらない")
    void dashboard_org_admin_self_to_system_admin_rejected() throws Exception {
        // 最後の管理者の保護（ROLE_004）に先に当たらないよう、2 人目の ADMIN を置く
        seedExisting(orgMember, ScopeType.ORGANIZATION, orgId, "ADMIN");
        String before = snapshot(orgAdmin, ScopeType.ORGANIZATION, orgId);
        setAuth(orgAdmin);
        dashboard(orgAdmin, "ORGANIZATION", orgId, "SYSTEM_ADMIN")
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("ROLE_001"));
        assertUnchanged(orgAdmin, ScopeType.ORGANIZATION, orgId, before);
    }

    @Test
    @DisplayName("ダッシュボード: 副部長は部員を MEMBER→DEPUTY_ADMIN にできる（許可リスト内・従来どおり）")
    void dashboard_team_deputy_allowed_ok() throws Exception {
        setAuth(teamDeputy);
        dashboard(teamMember, "TEAM", teamId, "DEPUTY_ADMIN").andExpect(status().isOk());
        assertThat(accessControlService.resolveEffectiveRoleName(teamMember, teamId, "TEAM"))
                .isEqualTo("DEPUTY_ADMIN");
    }

    @Test
    @DisplayName("ダッシュボード: 権限のない部員・他チームの部長が SYSTEM_ADMIN を指定すると従来の 403 COMMON_002")
    void dashboard_without_permission_forbidden() throws Exception {
        String before = snapshot(teamMember2, ScopeType.TEAM, teamId);
        for (Long actor : List.of(teamMember, otherTeamAdmin)) {
            setAuth(actor);
            dashboard(teamMember2, "TEAM", teamId, "SYSTEM_ADMIN")
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }
        assertThat(snapshot(teamMember2, ScopeType.TEAM, teamId)).isEqualTo(before);
    }

    // ---------------------------------------------------------------- helpers

    private void assertRejected(Long actor, String url, String roleName, Long target, ScopeType scope, Long scopeId)
            throws Exception {
        String before = snapshot(target, scope, scopeId);
        setAuth(actor);
        perform(url, roleName)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("ROLE_001"));
        assertUnchanged(target, scope, scopeId, before);
    }

    private void assertUnchanged(Long target, ScopeType scope, Long scopeId, String before) {
        assertThat(snapshot(target, scope, scopeId)).isEqualTo(before);
        assertThat(accessControlService.resolveEffectiveRoleName(target, scopeId, scope.name()))
                .isNotEqualTo("SYSTEM_ADMIN");
        assertThat(scopedSystemAdminRows()).isZero();
        if (!List.of(teamAdmin, teamAdmin2, orgAdmin).contains(target)) {
            assertThat(accessControlService.hasRoleOrAbove(target, scopeId, scope.name(), "ADMIN")).isFalse();
        }
    }

    private ResultActions perform(String url, String roleName) throws Exception {
        return mockMvc.perform(patch(url).contentType(MediaType.APPLICATION_JSON)
                .content("{\"roleId\":" + roleId(roleName) + "}"));
    }

    private ResultActions dashboard(Long target, String scopeType, Long scopeId, String roleName) throws Exception {
        return mockMvc.perform(patch("/api/v1/admin/dashboard/users/" + target + "/role")
                .param("scopeType", scopeType)
                .param("scopeId", scopeId.toString())
                .param("roleId", roleId(roleName).toString()));
    }

    private String teamUrl(Long userId) {
        return "/api/v1/teams/" + teamSlug + "/members/" + userId + "/role";
    }

    private String orgUrl(Long userId) {
        return "/api/v1/organizations/" + orgSlug + "/members/" + userId + "/role";
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private Long roleId(String name) {
        return ((Number) em.createNativeQuery("SELECT id FROM roles WHERE BINARY name = :n")
                .setParameter("n", name).getSingleResult()).longValue();
    }

    /**
     * 登録外の並行ロールを roles に置く（priority 1 = SYSTEM_ADMIN 相当の強さ）。大文字小文字だけが違う別名は
     * uq_roles_name（大文字小文字を区別しない照合順序）で roles に共存できないので、ここでは別綴りの名前で確かめる。
     */
    private void insertParallelRole(String name) {
        Number exists = (Number) em.createNativeQuery("SELECT COUNT(*) FROM roles WHERE BINARY name = :n")
                .setParameter("n", name).getSingleResult();
        if (exists.longValue() == 0) {
            em.createNativeQuery("INSERT INTO roles (name, display_name, priority, is_system, created_at, updated_at) "
                            + "VALUES (:n, :n, 1, 0, NOW(), NOW())")
                    .setParameter("n", name).executeUpdate();
        }
        em.flush();
        em.clear();
    }

    private String roleOf(Long userId, String scopeColumn, Long scopeId) {
        em.flush();
        em.clear();
        return (String) em.createNativeQuery("SELECT r.name FROM user_roles ur JOIN roles r ON r.id = ur.role_id "
                        + "WHERE ur.user_id = :u AND ur." + scopeColumn + " = :s")
                .setParameter("u", userId).setParameter("s", scopeId).getSingleResult();
    }

    /** このテストのチーム・組織に付いたスコープ付き SYSTEM_ADMIN 行の数（共有 DB の他試験の行は数えない）。 */
    private long scopedSystemAdminRows() {
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM user_roles ur JOIN roles r ON r.id = ur.role_id "
                + "WHERE r.name = 'SYSTEM_ADMIN' AND (ur.team_id = :t OR ur.organization_id = :o)")
                .setParameter("t", teamId).setParameter("o", orgId).getSingleResult()).longValue();
    }

    /** 対象の user_roles（id・ロール名）と在籍中の memberships（id・区分）と有効ロールを文字列にする。 */
    private String snapshot(Long userId, ScopeType scope, Long scopeId) {
        em.flush();
        em.clear();
        String column = scope == ScopeType.TEAM ? "team_id" : "organization_id";
        List<?> roles = em.createNativeQuery("SELECT CONCAT(ur.id, ':', r.name) FROM user_roles ur "
                        + "JOIN roles r ON r.id = ur.role_id WHERE ur.user_id = :u AND ur." + column + " = :s "
                        + "ORDER BY ur.id")
                .setParameter("u", userId).setParameter("s", scopeId).getResultList();
        List<?> memberships = em.createNativeQuery("SELECT CONCAT(id, ':', role_kind) FROM memberships "
                        + "WHERE user_id = :u AND scope_type = :t AND scope_id = :s AND left_at IS NULL ORDER BY id")
                .setParameter("u", userId).setParameter("t", scope.name()).setParameter("s", scopeId)
                .getResultList();
        return "user_roles=" + roles + " memberships=" + memberships
                + " effective=" + accessControlService.resolveEffectiveRoleName(userId, scopeId, scope.name());
    }

    /**
     * ユーザー作成＋MEMBER 在籍＋user_roles 行。MEMBER は実データの形（在籍＋暫定の user_roles MEMBER 行。
     * F01.2 03 招待手順 8）に合わせて直接 INSERT する（MembershipTestHelper#insertUserRole は MEMBER を受け付けない）。
     */
    private Long seed(String email, ScopeType scope, Long scopeId, String roleName) {
        Long uid = insertUser(email);
        MembershipTestHelper.insertMembership(em, uid, scope, scopeId, RoleKind.MEMBER);
        insertRoleRow(uid, scope, scopeId, roleName);
        return uid;
    }

    /** 既存の利用者のロール行を差し替える（前提づくり用）。 */
    private void seedExisting(Long userId, ScopeType scope, Long scopeId, String roleName) {
        String column = scope == ScopeType.TEAM ? "team_id" : "organization_id";
        em.createNativeQuery("DELETE FROM user_roles WHERE user_id = :u AND " + column + " = :s")
                .setParameter("u", userId).setParameter("s", scopeId).executeUpdate();
        insertRoleRow(userId, scope, scopeId, roleName);
        em.flush();
        em.clear();
    }

    private void insertRoleRow(Long uid, ScopeType scope, Long scopeId, String roleName) {
        Long tid = scope == ScopeType.TEAM ? scopeId : null;
        Long oid = scope == ScopeType.ORGANIZATION ? scopeId : null;
        if ("MEMBER".equals(roleName)) {
            RoleSeedSupport.ensureCanonical(em, "MEMBER");
            em.createNativeQuery("INSERT INTO user_roles (user_id, role_id, team_id, organization_id, created_at, "
                            + "updated_at) SELECT :u, id, :t, :o, NOW(), NOW() FROM roles WHERE name = 'MEMBER'")
                    .setParameter("u", uid).setParameter("t", tid).setParameter("o", oid).executeUpdate();
        } else {
            MembershipTestHelper.insertUserRole(em, uid, roleName, tid, oid);
        }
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
                                + "VALUES (:email, 'RCA', 'テスト', 'RCA テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", email)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM users WHERE email = :email")
                .setParameter("email", email).getSingleResult()).longValue();
    }

    private Long insertScope(String table, String name) {
        String sql = "teams".equals(table)
                ? "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                + "created_at, updated_at) VALUES (:name, 'PUBLIC', 1, 0, 0, "
                + "CONCAT('rca-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())"
                : "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                + "supporter_enabled, version, slug, created_at, updated_at) "
                + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                + "CONCAT('rca-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())";
        em.createNativeQuery(sql).setParameter("name", name).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM " + table + " WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
    }

    private String slugOf(String table, Long id) {
        return (String) em.createNativeQuery("SELECT slug FROM " + table + " WHERE id = :id")
                .setParameter("id", id).getSingleResult();
    }
}
