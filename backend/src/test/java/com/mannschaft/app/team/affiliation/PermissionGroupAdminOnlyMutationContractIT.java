package com.mannschaft.app.team.affiliation;

import com.mannschaft.app.common.featuregate.ExtendedScopeView;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.MembershipTestHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261211-1354（試練・実装前 red）: 権限グループの作成・更新・複製・削除・割当は、TEAM・ORGANIZATION とも
 * 当該スコープの ADMIN だけ（マスター裁定 2026-12-12）。
 *
 * <p>是正前は、ADMIN 専用権限（5 件の名前一覧）に入らない権限について {@code checkAdminOrAbove} しか見ておらず、
 * DEPUTY_ADMIN が MANAGE_SHIFTS・MANAGE_CHARTS 等を含むグループを作って自分へ割り当て、権限を自己付与できた。
 * 本 IT は実フィルタ・実判定（モックなし）で次を固定する。</p>
 * <ul>
 *   <li>AC1・AC3: 委譲なし／委譲済みの DEPUTY_ADMIN による作成・更新（権限の追加・targetRole 変更）・複製・削除は 403 で DB 不変。
 *       委譲権限（MANAGE_SHIFTS・MANAGE_CHARTS・RECEIPT_MANAGE）を含む場合と、含まない場合（DEPUTY_ADMIN の既定権限だけ）の両方</li>
 *   <li>AC2・AC3: DEPUTY_ADMIN による割当の追加（自己・他人）・外し・差し替えは 403 で、実効権限（/me/permissions）が変わらない</li>
 *   <li>AC4: ADMIN は作成 201・更新/複製/削除/割当 2xx。スコープの ADMIN でない SYSTEM_ADMIN は部外者（他テナントの ADMIN）と同じ応答</li>
 *   <li>AC5: DEPUTY_ADMIN は一覧を従来どおり閲覧できる。MEMBER・SUPPORTER・他テナントの ADMIN の応答は従来どおり</li>
 *   <li>AC6: 委譲権限を含むグループを持つメンバーの、DEPUTY_ADMIN による除名は 403（在籍・割当は残る）。ADMIN は除名できる。
 *       委譲権限グループを持たないメンバーの除名は従来どおり</li>
 *   <li>AC8: 番人。カタログの全権限・カタログに新しく足した権限について、DEPUTY_ADMIN のグループ操作は 403（権限名に依存しない）。
 *       新しい権限を含むグループを持つメンバーの DEPUTY_ADMIN による除名も 403（既定拒否）</li>
 * </ul>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261211-1354 権限グループの操作はスコープの ADMIN だけ（DEPUTY_ADMIN の自己付与の封止）")
class PermissionGroupAdminOnlyMutationContractIT extends TeamAffiliationItSupport {

    private static final List<String> DELEGATED = List.of("MANAGE_SHIFTS", "MANAGE_CHARTS", "RECEIPT_MANAGE");

    @Autowired
    private MockMvc mockMvc;

    /** ロールの上書き付与（assignRole）は HTTP の入口を持たないため、サービスを直接呼んで検査する（Codex 3 回目 1）。 */
    @Autowired
    private com.mannschaft.app.role.service.RoleService roleService;

    @Autowired
    private ObjectMapper objectMapper;

    /** 権限グループの所属スコープ。 */
    enum Scope { TEAM, ORGANIZATION }

    /** 操作者になる DEPUTY_ADMIN の種類。 */
    enum Deputy {
        /** 委譲なし（権限グループを持たない）。 */
        PLAIN,
        /** 委譲済み（委譲権限を含むグループを ADMIN から割り当てられている）。 */
        DELEGATED
    }

    /** 1 スコープ分のフィクスチャ。 */
    private record Fx(Scope scope, long scopeId, String base, long admin, long deputy, long delegatedDeputy,
                      long deputy2, long plainDeputy, long member, long supporter, long otherAdmin,
                      long delegatedGroup, long plainGroup, long memberGroup,
                      long groupedMember, long member2) {
        String scopeType() {
            return scope.name();
        }

        long actor(Deputy d) {
            return d == Deputy.PLAIN ? deputy : delegatedDeputy;
        }
    }

    private final Map<Scope, Fx> fx = new java.util.EnumMap<>(Scope.class);
    private long sysOnly;
    private String sfx;
    private String plainPerm;

    @BeforeEach
    void setUp() {
        seedAffiliationPermission();
        RoleSeed.ensure(em);
        sfx = Long.toString(System.nanoTime());
        sysOnly = newUser();
        MembershipTestHelper.insertUserRole(em, sysOnly, "SYSTEM_ADMIN", null, null);
        for (String name : DELEGATED) {
            ensurePermission(name, false);
        }
        // DEPUTY_ADMIN の既定権限（委譲権限ではない）。これだけを含むグループの操作も ADMIN 専用であることを固定する。
        plainPerm = "IT1354_PLAIN_" + sfx;
        ensurePermission(plainPerm, true);

        TeamFx team = newTeam();
        TeamFx otherTeam = newTeam();
        fx.put(Scope.TEAM, buildFx(Scope.TEAM, team.id(), "/api/v1/teams/" + team.slug(), otherTeam.id()));
        OrgFx org = newOrg();
        OrgFx otherOrg = newOrg();
        fx.put(Scope.ORGANIZATION, buildFx(Scope.ORGANIZATION, org.id(), "/api/v1/organizations/" + org.slug(),
                otherOrg.id()));
        em.flush();
        em.clear();
    }

    private Fx buildFx(Scope scope, long scopeId, String base, long otherScopeId) {
        long admin = newUser();
        long deputy = newUser();
        long delegatedDeputy = newUser();
        long deputy2 = newUser();
        long plainDeputy = newUser();
        long member = newUser();
        long supporter = newUser();
        long otherAdmin = newUser();
        join(admin, scope, scopeId, "ADMIN");
        join(deputy, scope, scopeId, "DEPUTY_ADMIN");
        join(delegatedDeputy, scope, scopeId, "DEPUTY_ADMIN");
        join(deputy2, scope, scopeId, "DEPUTY_ADMIN");
        join(plainDeputy, scope, scopeId, "DEPUTY_ADMIN");
        join(member, scope, scopeId, null);
        MembershipTestHelper.insertMembership(em, supporter, scopeType(scope), scopeId, RoleKind.SUPPORTER);
        join(otherAdmin, scope, otherScopeId, "ADMIN");
        // 裁定 2026-12-15: 割当の有無で判定する。MEMBER 対象グループの割当を持つ MEMBER と、割当を持たない MEMBER。
        // 所属は memberships だけ（user_roles の MEMBER 行は作らない）。ロール変更・ブロックの対象に使う。
        long groupedMember = newUser();
        long member2 = newUser();
        join(groupedMember, scope, scopeId, null);
        join(member2, scope, scopeId, null);

        List<Long> delegatedIds = DELEGATED.stream().map(this::permissionId).toList();
        long delegatedGroup = insertGroup(scope, scopeId, "DEPUTY_ADMIN", "委譲-" + sfx, admin, delegatedIds);
        long plainGroup = insertGroup(scope, scopeId, "DEPUTY_ADMIN", "既定-" + sfx, admin,
                List.of(permissionId(plainPerm)));
        long memberGroup = insertGroup(scope, scopeId, "MEMBER", "メンバー-" + sfx, admin,
                List.of(permissionId(plainPerm)));
        insertAssignment(delegatedDeputy, delegatedGroup, admin);
        insertAssignment(plainDeputy, plainGroup, admin);
        insertAssignment(groupedMember, memberGroup, admin);
        return new Fx(scope, scopeId, base, admin, deputy, delegatedDeputy, deputy2, plainDeputy, member, supporter,
                otherAdmin, delegatedGroup, plainGroup, memberGroup, groupedMember, member2);
    }

    // =====================================================================
    // フィクスチャの道具
    // =====================================================================

    /** roles の seed（SUPPORTER・SYSTEM_ADMIN・GUEST も使う）。 */
    private static final class RoleSeed {
        static void ensure(jakarta.persistence.EntityManager em) {
            for (String role : List.of("SYSTEM_ADMIN", "ADMIN", "DEPUTY_ADMIN", "MEMBER", "SUPPORTER", "GUEST")) {
                com.mannschaft.app.support.test.RoleSeedSupport.ensureCanonical(em, role);
            }
        }
    }

    private static ScopeType scopeType(Scope scope) {
        return scope == Scope.TEAM ? ScopeType.TEAM : ScopeType.ORGANIZATION;
    }

    private void join(long userId, Scope scope, long scopeId, String roleName) {
        MembershipTestHelper.insertMembership(em, userId, scopeType(scope), scopeId, RoleKind.MEMBER);
        if (roleName != null) {
            MembershipTestHelper.insertUserRole(em, userId, roleName,
                    scope == Scope.TEAM ? scopeId : null, scope == Scope.ORGANIZATION ? scopeId : null);
        }
    }

    private void ensurePermission(String name, boolean deputyDefault) {
        em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                        + "SELECT :n, :n, 'TEAM', NOW(), NOW() FROM DUAL "
                        + "WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = :n)")
                .setParameter("n", name).executeUpdate();
        if (deputyDefault) {
            em.createNativeQuery("INSERT INTO role_permissions (role_id, permission_id, is_default, created_at) "
                            + "SELECT r.id, p.id, 1, NOW() FROM roles r, permissions p "
                            + "WHERE r.name = 'DEPUTY_ADMIN' AND p.name = :n AND NOT EXISTS ("
                            + "SELECT 1 FROM role_permissions rp WHERE rp.role_id = r.id AND rp.permission_id = p.id)")
                    .setParameter("n", name).executeUpdate();
        }
    }

    private long permissionId(String name) {
        return ((Number) em.createNativeQuery("SELECT id FROM permissions WHERE name = :n")
                .setParameter("n", name).getSingleResult()).longValue();
    }

    private long insertGroup(Scope scope, long scopeId, String targetRole, String name, Long createdBy,
                             List<Long> permissionIds) {
        String uniqueName = name + "-" + System.nanoTime();
        em.createNativeQuery("INSERT INTO permission_groups (team_id, organization_id, target_role, name, created_by, "
                        + "deleted_at, created_at, updated_at) VALUES (:t, :o, :r, :n, :c, NULL, NOW(), NOW())")
                .setParameter("t", scope == Scope.TEAM ? scopeId : null)
                .setParameter("o", scope == Scope.ORGANIZATION ? scopeId : null)
                .setParameter("r", targetRole)
                .setParameter("n", uniqueName)
                .setParameter("c", createdBy)
                .executeUpdate();
        long id = ((Number) em.createNativeQuery("SELECT id FROM permission_groups WHERE name = :n")
                .setParameter("n", uniqueName).getSingleResult()).longValue();
        for (Long permissionId : permissionIds) {
            em.createNativeQuery("INSERT INTO permission_group_permissions (group_id, permission_id, created_at) "
                            + "VALUES (:g, :p, NOW())")
                    .setParameter("g", id).setParameter("p", permissionId).executeUpdate();
        }
        return id;
    }

    private void insertAssignment(long userId, long groupId, Long assignedBy) {
        em.createNativeQuery("INSERT INTO user_permission_groups (user_id, group_id, assigned_by, created_at) "
                        + "VALUES (:u, :g, :a, NOW())")
                .setParameter("u", userId).setParameter("g", groupId).setParameter("a", assignedBy).executeUpdate();
    }

    // =====================================================================
    // DB の観測
    // =====================================================================

    /** スコープ内の権限グループの全状態（未削除の行の id・名前・対象ロール・権限 id）。 */
    private List<String> groupsSnapshot(Fx f) {
        em.flush();
        em.clear();
        String column = f.scope() == Scope.TEAM ? "team_id" : "organization_id";
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery("SELECT g.id, g.name, g.target_role, g.deleted_at, "
                        + "(SELECT GROUP_CONCAT(pgp.permission_id ORDER BY pgp.permission_id) "
                        + " FROM permission_group_permissions pgp WHERE pgp.group_id = g.id) "
                        + "FROM permission_groups g WHERE g." + column + " = :s ORDER BY g.id")
                .setParameter("s", f.scopeId()).getResultList();
        List<String> result = new ArrayList<>();
        for (Object[] row : rows) {
            result.add(row[0] + "|" + row[1] + "|" + row[2] + "|" + row[3] + "|" + row[4]);
        }
        return result;
    }

    /** スコープ内の全割当（user_id:group_id）。 */
    private List<String> assignmentsSnapshot(Fx f) {
        em.flush();
        em.clear();
        String column = f.scope() == Scope.TEAM ? "team_id" : "organization_id";
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery("SELECT upg.user_id, upg.group_id FROM user_permission_groups upg "
                        + "JOIN permission_groups g ON g.id = upg.group_id WHERE g." + column + " = :s "
                        + "ORDER BY upg.user_id, upg.group_id")
                .setParameter("s", f.scopeId()).getResultList();
        List<String> result = new ArrayList<>();
        for (Object[] row : rows) {
            result.add(row[0] + ":" + row[1]);
        }
        return result;
    }

    private boolean hasUserRole(Fx f, long userId) {
        em.flush();
        em.clear();
        String column = f.scope() == Scope.TEAM ? "team_id" : "organization_id";
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM user_roles WHERE user_id = :u AND " + column
                        + " = :s").setParameter("u", userId).setParameter("s", f.scopeId()).getSingleResult())
                .longValue() > 0;
    }

    private boolean hasActiveMembership(Fx f, long userId) {
        em.flush();
        em.clear();
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM memberships WHERE user_id = :u "
                        + "AND scope_type = :t AND scope_id = :s AND left_at IS NULL")
                .setParameter("u", userId).setParameter("t", f.scopeType()).setParameter("s", f.scopeId())
                .getSingleResult()).longValue() > 0;
    }

    // =====================================================================
    // HTTP
    // =====================================================================

    private MvcResult call(MockHttpServletRequestBuilder request, long actor) throws Exception {
        return mockMvc.perform(request.with(user(String.valueOf(actor)))).andReturn();
    }

    private String body(Object value) throws Exception {
        return objectMapper.writeValueAsString(value);
    }

    private MvcResult create(Fx f, long actor, String targetRole, List<Long> permissionIds) throws Exception {
        return call(post(f.base() + "/permission-groups").contentType(MediaType.APPLICATION_JSON)
                .content(body(Map.of("name", "new-" + System.nanoTime(), "targetRole", targetRole,
                        "permissionIds", permissionIds))), actor);
    }

    /** 管理画面 API（/api/v1/admin/permission-groups）経由の作成。 */
    private MvcResult adminCreate(Fx f, long actor, List<Long> permissionIds) throws Exception {
        return call(post("/api/v1/admin/permission-groups").param("scopeType", f.scopeType())
                .param("scopeId", String.valueOf(f.scopeId())).contentType(MediaType.APPLICATION_JSON)
                .content(body(Map.of("name", "adm-" + System.nanoTime(), "targetRole", "DEPUTY_ADMIN",
                        "permissionIds", permissionIds))), actor);
    }

    private MvcResult update(Fx f, long actor, long groupId, String targetRole, List<Long> permissionIds)
            throws Exception {
        return call(patch(f.base() + "/permission-groups/{id}", groupId).header(ExtendedScopeView.HEADER_NAME, "OPEN").contentType(MediaType.APPLICATION_JSON)
                .content(body(Map.of("name", "upd-" + System.nanoTime(), "targetRole", targetRole,
                        "permissionIds", permissionIds))), actor);
    }

    private MvcResult adminUpdate(long actor, long groupId, List<Long> permissionIds) throws Exception {
        return call(put("/api/v1/admin/permission-groups/{id}", groupId).header(ExtendedScopeView.HEADER_NAME, "OPEN").contentType(MediaType.APPLICATION_JSON)
                .content(body(Map.of("name", "aupd-" + System.nanoTime(), "targetRole", "DEPUTY_ADMIN",
                        "permissionIds", permissionIds))), actor);
    }

    private MvcResult duplicate(long actor, long groupId) throws Exception {
        return call(post("/api/v1/admin/permission-groups/{id}/duplicate", groupId), actor);
    }

    private MvcResult remove(Fx f, long actor, long groupId) throws Exception {
        return call(delete(f.base() + "/permission-groups/{id}", groupId), actor);
    }

    private MvcResult adminRemove(long actor, long groupId) throws Exception {
        return call(delete("/api/v1/admin/permission-groups/{id}", groupId), actor);
    }

    private MvcResult assign(Fx f, long actor, long targetUserId, List<Long> groupIds) throws Exception {
        return call(put(f.base() + "/members/{u}/permission-groups", targetUserId)
                .contentType(MediaType.APPLICATION_JSON).content(body(Map.of("groupIds", groupIds))), actor);
    }

    private MvcResult adminAssign(Fx f, long actor, long groupId, long targetUserId) throws Exception {
        return call(patch("/api/v1/admin/permission-groups/{id}/assign/{u}", groupId, targetUserId)
                .param("scopeType", f.scopeType()).param("scopeId", String.valueOf(f.scopeId())), actor);
    }

    private MvcResult adminUnassign(Fx f, long actor, long groupId, long targetUserId) throws Exception {
        return call(patch("/api/v1/admin/permission-groups/{id}/unassign/{u}", groupId, targetUserId)
                .param("scopeType", f.scopeType()).param("scopeId", String.valueOf(f.scopeId())), actor);
    }

    private MvcResult removeMember(Fx f, long actor, long targetUserId) throws Exception {
        return call(delete(f.base() + "/members/{u}", targetUserId), actor);
    }

    private List<String> myPermissions(Fx f, long actor) throws Exception {
        em.flush();
        em.clear();
        MvcResult result = call(get(f.base() + "/me/permissions"), actor);
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        List<String> names = new ArrayList<>();
        json(result).get("data").get("permissions").forEach(n -> names.add(n.asText()));
        names.sort(String::compareTo);
        return names;
    }

    private JsonNode json(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private static int status(MvcResult result) {
        return result.getResponse().getStatus();
    }

    private String errorCode(MvcResult result) throws Exception {
        JsonNode error = json(result).get("error");
        return error == null ? null : error.get("code").asText();
    }

    private void assertForbidden(MvcResult result, String label) throws Exception {
        assertThat(status(result)).as(label + " status").isEqualTo(403);
        assertThat(errorCode(result)).as(label + " code").isEqualTo("COMMON_002");
    }

    /**
     * 割当を持つ対象の除名・ロール変更・ブロックを ADMIN 以外が試みたときの応答（403 ROLE_021）。
     * FE は ROLE_021 のときだけ「割当を持つメンバーは管理者だけが操作できる」と理由を出し、他の 403 と区別する。
     */
    private void assertAssignedAdminOnly(MvcResult result, String label) throws Exception {
        assertThat(status(result)).as(label + " status").isEqualTo(403);
        assertThat(errorCode(result)).as(label + " code").isEqualTo("ROLE_021");
    }

    /** 操作に使う権限の組（委譲権限 1 件ずつ・委譲権限を含まない DEPUTY_ADMIN 既定権限）。 */
    private List<List<Long>> permissionSets() {
        List<List<Long>> sets = new ArrayList<>();
        for (String name : DELEGATED) {
            sets.add(List.of(permissionId(name)));
        }
        sets.add(List.of(permissionId(plainPerm)));
        return sets;
    }

    static Stream<Arguments> scopesAndDeputies() {
        return Stream.of(Scope.values()).flatMap(s -> Stream.of(Deputy.values()).map(d -> Arguments.of(s, d)));
    }

    // =====================================================================
    // AC1・AC3: 作成・更新・複製・削除
    // =====================================================================

    @Nested
    @DisplayName("AC1・AC3: DEPUTY_ADMIN による作成・更新・複製・削除は 403 で DB 不変（委譲権限の有無・委譲の有無を問わない）")
    class GroupMutation {

        @ParameterizedTest(name = "{0} {1}")
        @MethodSource("com.mannschaft.app.team.affiliation.PermissionGroupAdminOnlyMutationContractIT#scopesAndDeputies")
        @DisplayName("作成（スコープ API・管理画面 API）は委譲権限を含んでも含まなくても 403 でグループは作られない")
        void 作成は403(Scope scope, Deputy deputy) throws Exception {
            Fx f = fx.get(scope);
            long actor = f.actor(deputy);
            List<String> before = groupsSnapshot(f);
            for (List<Long> perms : permissionSets()) {
                assertForbidden(create(f, actor, "DEPUTY_ADMIN", perms), "create perms=" + perms);
                assertForbidden(create(f, actor, "MEMBER", List.of(permissionId(plainPerm))), "create MEMBER");
                assertForbidden(adminCreate(f, actor, perms), "admin create perms=" + perms);
            }
            assertThat(groupsSnapshot(f)).isEqualTo(before);
        }

        @ParameterizedTest(name = "{0} {1}")
        @MethodSource("com.mannschaft.app.team.affiliation.PermissionGroupAdminOnlyMutationContractIT#scopesAndDeputies")
        @DisplayName("更新（権限の追加・targetRole 変更・名前だけ）は 403 でグループは変わらない")
        void 更新は403(Scope scope, Deputy deputy) throws Exception {
            Fx f = fx.get(scope);
            long actor = f.actor(deputy);
            List<String> before = groupsSnapshot(f);
            long plain = permissionId(plainPerm);
            for (List<Long> perms : permissionSets()) {
                List<Long> added = new ArrayList<>(perms);
                if (!added.contains(plain)) {
                    added.add(plain);
                }
                assertForbidden(update(f, actor, f.plainGroup(), "DEPUTY_ADMIN", added), "add perms=" + perms);
                assertForbidden(adminUpdate(actor, f.plainGroup(), added), "admin add perms=" + perms);
            }
            // targetRole の変更（MEMBER 向け → DEPUTY_ADMIN 向け）
            assertForbidden(update(f, actor, f.memberGroup(), "DEPUTY_ADMIN", List.of(plain)), "targetRole");
            // 権限を変えない名前だけの変更・委譲権限グループからの剥奪
            assertForbidden(update(f, actor, f.plainGroup(), "DEPUTY_ADMIN", List.of(plain)), "rename");
            assertForbidden(update(f, actor, f.delegatedGroup(), "DEPUTY_ADMIN",
                    List.of(permissionId("MANAGE_SHIFTS"))), "strip");
            assertThat(groupsSnapshot(f)).isEqualTo(before);
        }

        @ParameterizedTest(name = "{0} {1}")
        @MethodSource("com.mannschaft.app.team.affiliation.PermissionGroupAdminOnlyMutationContractIT#scopesAndDeputies")
        @DisplayName("複製・削除は 403 でグループと割当は残る")
        void 複製と削除は403(Scope scope, Deputy deputy) throws Exception {
            Fx f = fx.get(scope);
            long actor = f.actor(deputy);
            List<String> groupsBefore = groupsSnapshot(f);
            List<String> assignmentsBefore = assignmentsSnapshot(f);
            for (long groupId : List.of(f.plainGroup(), f.delegatedGroup(), f.memberGroup())) {
                assertForbidden(duplicate(actor, groupId), "duplicate " + groupId);
                assertForbidden(remove(f, actor, groupId), "delete " + groupId);
                assertForbidden(adminRemove(actor, groupId), "admin delete " + groupId);
            }
            assertThat(groupsSnapshot(f)).isEqualTo(groupsBefore);
            assertThat(assignmentsSnapshot(f)).isEqualTo(assignmentsBefore);
        }
    }

    // =====================================================================
    // AC2・AC3: 割当
    // =====================================================================

    @Nested
    @DisplayName("AC2・AC3: DEPUTY_ADMIN による割当の追加・外し・差し替えは 403 で実効権限が変わらない")
    class Assignment {

        @ParameterizedTest(name = "{0} {1}")
        @MethodSource("com.mannschaft.app.team.affiliation.PermissionGroupAdminOnlyMutationContractIT#scopesAndDeputies")
        @DisplayName("自己割当・他人への割当（スコープ API・管理画面 API）は 403")
        void 追加は403(Scope scope, Deputy deputy) throws Exception {
            Fx f = fx.get(scope);
            long actor = f.actor(deputy);
            List<String> actorPermsBefore = myPermissions(f, actor);
            List<String> otherPermsBefore = myPermissions(f, f.deputy2());
            List<String> before = assignmentsSnapshot(f);
            List<Long> current = deputy == Deputy.DELEGATED ? List.of(f.delegatedGroup()) : List.of();
            for (long groupId : List.of(f.delegatedGroup(), f.plainGroup())) {
                List<Long> self = new ArrayList<>(current);
                if (!self.contains(groupId)) {
                    self.add(groupId);
                }
                assertForbidden(assign(f, actor, actor, self), "self " + groupId);
                assertForbidden(assign(f, actor, f.deputy2(), List.of(groupId)), "other " + groupId);
                assertForbidden(adminAssign(f, actor, groupId, actor), "admin self " + groupId);
                assertForbidden(adminAssign(f, actor, groupId, f.deputy2()), "admin other " + groupId);
            }
            assertThat(assignmentsSnapshot(f)).isEqualTo(before);
            assertThat(myPermissions(f, actor)).isEqualTo(actorPermsBefore);
            assertThat(myPermissions(f, f.deputy2())).isEqualTo(otherPermsBefore);
        }

        @ParameterizedTest(name = "{0} {1}")
        @MethodSource("com.mannschaft.app.team.affiliation.PermissionGroupAdminOnlyMutationContractIT#scopesAndDeputies")
        @DisplayName("外し・差し替え（委譲権限グループ・既定権限グループのどちらも）は 403 で割当は残る")
        void 外しと差し替えは403(Scope scope, Deputy deputy) throws Exception {
            Fx f = fx.get(scope);
            long actor = f.actor(deputy);
            List<String> delegatedPermsBefore = myPermissions(f, f.delegatedDeputy());
            List<String> before = assignmentsSnapshot(f);
            // 委譲権限グループを持つ者・既定権限グループだけを持つ者の割当を外す・差し替える
            assertForbidden(assign(f, actor, f.plainDeputy(), List.of()), "unassign plain");
            assertForbidden(assign(f, actor, f.plainDeputy(), List.of(f.delegatedGroup())), "replace plain");
            assertForbidden(adminUnassign(f, actor, f.plainGroup(), f.plainDeputy()), "admin unassign plain");
            if (deputy == Deputy.PLAIN) {
                assertForbidden(assign(f, actor, f.delegatedDeputy(), List.of()), "unassign delegated");
                assertForbidden(assign(f, actor, f.delegatedDeputy(), List.of(f.plainGroup())), "replace delegated");
                assertForbidden(adminUnassign(f, actor, f.delegatedGroup(), f.delegatedDeputy()),
                        "admin unassign delegated");
            } else {
                // 委譲済み DEPUTY が自分の割当を外す・差し替える
                assertForbidden(assign(f, actor, actor, List.of()), "self unassign");
                assertForbidden(assign(f, actor, actor, List.of(f.plainGroup())), "self replace");
            }
            assertThat(assignmentsSnapshot(f)).isEqualTo(before);
            assertThat(myPermissions(f, f.delegatedDeputy())).isEqualTo(delegatedPermsBefore);
        }

        @ParameterizedTest(name = "{0} {1}")
        @MethodSource("com.mannschaft.app.team.affiliation.PermissionGroupAdminOnlyMutationContractIT#scopesAndDeputies")
        @DisplayName("Codex指摘1: 対象が所属メンバー・他テナントの利用者・存在しない ID のどれでも同じ 403 本文（スコープ API・管理画面 API）")
        void 対象の状態で応答が変わらない(Scope scope, Deputy deputy) throws Exception {
            Fx f = fx.get(scope);
            long actor = f.actor(deputy);
            long missingUserId = 9_000_000_000L;
            List<String> before = assignmentsSnapshot(f);
            for (long groupId : List.of(f.delegatedGroup(), f.plainGroup())) {
                List<String> scopeBodies = new ArrayList<>();
                List<String> adminAssignBodies = new ArrayList<>();
                List<String> adminUnassignBodies = new ArrayList<>();
                for (long target : new long[] {f.member(), f.otherAdmin(), missingUserId}) {
                    MvcResult scoped = assign(f, actor, target, List.of(groupId));
                    MvcResult admin = adminAssign(f, actor, groupId, target);
                    MvcResult adminOff = adminUnassign(f, actor, groupId, target);
                    assertForbidden(scoped, "scope " + target);
                    assertForbidden(admin, "admin assign " + target);
                    assertForbidden(adminOff, "admin unassign " + target);
                    scopeBodies.add(scoped.getResponse().getContentAsString());
                    adminAssignBodies.add(admin.getResponse().getContentAsString());
                    adminUnassignBodies.add(adminOff.getResponse().getContentAsString());
                }
                assertThat(scopeBodies).as("scope API bodies").containsOnly(scopeBodies.get(0));
                assertThat(adminAssignBodies).as("admin assign bodies").containsOnly(adminAssignBodies.get(0));
                assertThat(adminUnassignBodies).as("admin unassign bodies")
                        .containsOnly(adminUnassignBodies.get(0));
            }
            assertThat(assignmentsSnapshot(f)).isEqualTo(before);
        }

        @ParameterizedTest(name = "{0} {1}")
        @MethodSource("com.mannschaft.app.team.affiliation.PermissionGroupAdminOnlyMutationContractIT#scopesAndDeputies")
        @DisplayName("Codex再検分2: 他スコープの課金グループ ID を渡しても自スコープの課金グループと同じ 403 本文（スコープ API・管理画面 API）")
        void 他スコープの課金グループでも応答は同じ(Scope scope, Deputy deputy) throws Exception {
            Fx f = fx.get(scope);
            long actor = f.actor(deputy);
            String billing = scope == Scope.TEAM ? "MANAGE_TEAM_BILLING" : "MANAGE_ORGANIZATION_BILLING";
            ensurePermission(billing, false);
            long otherScopeId = ((Number) em.createNativeQuery(
                            "SELECT COALESCE(team_id, organization_id) FROM user_roles WHERE user_id = :u")
                    .setParameter("u", f.otherAdmin()).getSingleResult()).longValue();
            long ownBilling = insertGroup(scope, f.scopeId(), "DEPUTY_ADMIN", "自スコープ課金", f.admin(),
                    List.of(permissionId(billing)));
            long foreignBilling = insertGroup(scope, otherScopeId, "DEPUTY_ADMIN", "他スコープ課金", f.otherAdmin(),
                    List.of(permissionId(billing)));
            em.flush();
            List<String> before = assignmentsSnapshot(f);

            MvcResult ownScoped = assign(f, actor, f.deputy2(), List.of(ownBilling));
            MvcResult foreignScoped = assign(f, actor, f.deputy2(), List.of(foreignBilling));
            MvcResult ownAdmin = adminAssign(f, actor, ownBilling, f.deputy2());
            MvcResult foreignAdmin = adminAssign(f, actor, foreignBilling, f.deputy2());
            MvcResult ownAdminOff = adminUnassign(f, actor, ownBilling, f.deputy2());
            MvcResult foreignAdminOff = adminUnassign(f, actor, foreignBilling, f.deputy2());
            for (MvcResult r : List.of(ownScoped, foreignScoped, ownAdmin, foreignAdmin, ownAdminOff, foreignAdminOff)) {
                assertForbidden(r, "billing");
            }
            assertThat(foreignScoped.getResponse().getContentAsString())
                    .isEqualTo(ownScoped.getResponse().getContentAsString());
            assertThat(foreignAdmin.getResponse().getContentAsString())
                    .isEqualTo(ownAdmin.getResponse().getContentAsString());
            assertThat(foreignAdminOff.getResponse().getContentAsString())
                    .isEqualTo(ownAdminOff.getResponse().getContentAsString());
            assertThat(assignmentsSnapshot(f)).isEqualTo(before);
        }
    }

    // =====================================================================
    // AC4: ADMIN・SYSTEM_ADMIN
    // =====================================================================

    @Nested
    @DisplayName("AC4: ADMIN は全操作 2xx、スコープの ADMIN でない SYSTEM_ADMIN は部外者と同じ応答")
    class AdminAndSystemAdmin {

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("ADMIN は作成 201・更新 200・複製 201・割当 200・外し 200・削除 204（委譲権限を含むグループでも）")
        void ADMINは全操作できる(Scope scope) throws Exception {
            Fx f = fx.get(scope);
            List<Long> delegated = DELEGATED.stream().map(PermissionGroupAdminOnlyMutationContractIT.this::permissionId)
                    .toList();
            MvcResult created = create(f, f.admin(), "DEPUTY_ADMIN", delegated);
            assertThat(status(created)).isEqualTo(201);
            long newGroup = json(created).get("data").get("id").asLong();
            assertThat(status(adminCreate(f, f.admin(), List.of(permissionId(plainPerm))))).isEqualTo(201);
            assertThat(status(update(f, f.admin(), f.plainGroup(), "DEPUTY_ADMIN",
                    List.of(permissionId(plainPerm), permissionId("MANAGE_SHIFTS"))))).isEqualTo(200);
            assertThat(status(duplicate(f.admin(), f.delegatedGroup()))).isEqualTo(201);
            assertThat(status(assign(f, f.admin(), f.deputy(), List.of(newGroup)))).isEqualTo(200);
            assertThat(myPermissions(f, f.deputy())).contains("MANAGE_SHIFTS");
            assertThat(status(assign(f, f.admin(), f.deputy(), List.of()))).isEqualTo(200);
            assertThat(myPermissions(f, f.deputy())).doesNotContain("MANAGE_SHIFTS");
            assertThat(status(adminAssign(f, f.admin(), f.plainGroup(), f.deputy2()))).isEqualTo(200);
            assertThat(status(adminUnassign(f, f.admin(), f.plainGroup(), f.deputy2()))).isEqualTo(200);
            assertThat(status(remove(f, f.admin(), newGroup))).isEqualTo(204);
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("SYSTEM_ADMIN 単独は他テナントの ADMIN と同じ status・error.code（作成・割当 403、更新・複製・削除 404 ROLE_006）")
        void SYSTEM_ADMINは部外者と同じ(Scope scope) throws Exception {
            Fx f = fx.get(scope);
            List<String> groupsBefore = groupsSnapshot(f);
            List<String> assignmentsBefore = assignmentsSnapshot(f);
            List<Long> perms = List.of(permissionId(plainPerm));
            for (long actor : new long[] {sysOnly, f.otherAdmin()}) {
                assertForbidden(create(f, actor, "DEPUTY_ADMIN", perms), "create actor=" + actor);
                assertForbidden(adminCreate(f, actor, perms), "admin create actor=" + actor);
                assertForbidden(assign(f, actor, f.deputy2(), List.of(f.plainGroup())), "assign actor=" + actor);
                for (MvcResult r : List.of(update(f, actor, f.plainGroup(), "DEPUTY_ADMIN", perms),
                        duplicate(actor, f.plainGroup()), remove(f, actor, f.plainGroup()))) {
                    assertThat(status(r)).as("concealed actor=%d", actor).isEqualTo(404);
                    assertThat(errorCode(r)).isEqualTo("ROLE_006");
                }
            }
            assertThat(groupsSnapshot(f)).isEqualTo(groupsBefore);
            assertThat(assignmentsSnapshot(f)).isEqualTo(assignmentsBefore);
        }
    }

    // =====================================================================
    // AC5: 閲覧の回帰・他ロールの応答
    // =====================================================================

    @Nested
    @DisplayName("AC5: 閲覧は ADMIN・DEPUTY_ADMIN のまま、MEMBER・SUPPORTER・他テナントの ADMIN の応答は従来どおり")
    class ReadAndOthers {

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("DEPUTY_ADMIN（委譲なし・委譲済み）は一覧を 200 で読める。MEMBER・SUPPORTER・他テナントの ADMIN・SYSTEM_ADMIN 単独は 403")
        void 一覧の閲覧(Scope scope) throws Exception {
            Fx f = fx.get(scope);
            for (long reader : new long[] {f.admin(), f.deputy(), f.delegatedDeputy()}) {
                MvcResult r = call(get(f.base() + "/permission-groups"), reader);
                assertThat(status(r)).as("reader=%d", reader).isEqualTo(200);
                assertThat(json(r).get("data").size()).isGreaterThanOrEqualTo(3);
            }
            for (long denied : new long[] {f.member(), f.supporter(), f.otherAdmin(), sysOnly}) {
                assertThat(status(call(get(f.base() + "/permission-groups"), denied))).as("denied=%d", denied)
                        .isEqualTo(403);
            }
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("MEMBER・SUPPORTER: 作成・割当は 403 COMMON_002、更新・複製・削除は不在と同じ 404 ROLE_006")
        void MEMBERとSUPPORTERの応答(Scope scope) throws Exception {
            Fx f = fx.get(scope);
            List<String> groupsBefore = groupsSnapshot(f);
            List<Long> perms = List.of(permissionId(plainPerm));
            for (long actor : new long[] {f.member(), f.supporter()}) {
                assertForbidden(create(f, actor, "MEMBER", perms), "create actor=" + actor);
                assertForbidden(assign(f, actor, f.member(), List.of(f.memberGroup())), "assign actor=" + actor);
                for (MvcResult r : List.of(update(f, actor, f.memberGroup(), "MEMBER", perms),
                        duplicate(actor, f.memberGroup()), remove(f, actor, f.memberGroup()))) {
                    assertThat(status(r)).as("concealed actor=%d", actor).isEqualTo(404);
                    assertThat(errorCode(r)).isEqualTo("ROLE_006");
                }
            }
            assertThat(groupsSnapshot(f)).isEqualTo(groupsBefore);
        }
    }

    // =====================================================================
    // AC6・AC7・AC9: 割当を持つメンバーの除名・ロール変更・ブロック（マスター裁定 2026-12-15）
    // =====================================================================

    private long roleId(String name) {
        return ((Number) em.createNativeQuery("SELECT id FROM roles WHERE name = :n")
                .setParameter("n", name).getSingleResult()).longValue();
    }

    private MvcResult changeRole(Fx f, long actor, long targetUserId, String roleName) throws Exception {
        return call(patch(f.base() + "/members/{u}/role", targetUserId).contentType(MediaType.APPLICATION_JSON)
                .content(body(Map.of("roleId", roleId(roleName)))), actor);
    }

    private MvcResult block(Fx f, long actor, long targetUserId) throws Exception {
        return call(post(f.base() + "/blocks").contentType(MediaType.APPLICATION_JSON)
                .content(body(Map.of("userId", targetUserId, "reason", "IT1354"))), actor);
    }

    private MvcResult unblock(Fx f, long actor, long targetUserId) throws Exception {
        return call(delete(f.base() + "/blocks/{u}", targetUserId), actor);
    }

    /** 対象のスコープ内のロール名（user_roles の行。無ければ null）。 */
    private String userRoleName(Fx f, long userId) {
        em.flush();
        em.clear();
        String column = f.scope() == Scope.TEAM ? "team_id" : "organization_id";
        @SuppressWarnings("unchecked")
        List<Object> rows = em.createNativeQuery("SELECT r.name FROM user_roles ur JOIN roles r ON r.id = ur.role_id "
                        + "WHERE ur.user_id = :u AND ur." + column + " = :s")
                .setParameter("u", userId).setParameter("s", f.scopeId()).getResultList();
        return rows.isEmpty() ? null : rows.get(0).toString();
    }

    /** 在籍中の区分（memberships.role_kind。無ければ null）。 */
    private String activeRoleKind(Fx f, long userId) {
        em.flush();
        em.clear();
        @SuppressWarnings("unchecked")
        List<Object> rows = em.createNativeQuery("SELECT role_kind FROM memberships WHERE user_id = :u "
                        + "AND scope_type = :t AND scope_id = :s AND left_at IS NULL")
                .setParameter("u", userId).setParameter("t", f.scopeType()).setParameter("s", f.scopeId())
                .getResultList();
        return rows.isEmpty() ? null : rows.get(0).toString();
    }

    private boolean blocked(Fx f, long userId) {
        em.flush();
        em.clear();
        String sql = f.scope() == Scope.TEAM
                ? "SELECT COUNT(*) FROM team_blocks WHERE team_id = :s AND user_id = :u"
                : "SELECT COUNT(*) FROM organization_blocks WHERE organization_id = :s AND user_id = :u";
        return ((Number) em.createNativeQuery(sql).setParameter("s", f.scopeId()).setParameter("u", userId)
                .getSingleResult()).longValue() > 0;
    }

    private List<String> assignmentsOf(Fx f, long userId) {
        return assignmentsSnapshot(f).stream().filter(a -> a.startsWith(userId + ":")).toList();
    }

    @Nested
    @DisplayName("AC6: 権限グループの割当を 1 件でも持つメンバーの除名は ADMIN だけ（割当の権限の中身を問わない）")
    class RemoveMember {

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("DEPUTY_ADMIN が割当を持つメンバー（委譲権限のグループ・DEPUTY_ADMIN 既定権限だけのグループ）を除名すると 403 で、在籍・ロール・割当は残る")
        void DEPUTYによる割当持ちメンバーの除名は403(Scope scope) throws Exception {
            Fx f = fx.get(scope);
            List<String> before = assignmentsSnapshot(f);
            for (long target : new long[] {f.delegatedDeputy(), f.plainDeputy()}) {
                assertAssignedAdminOnly(removeMember(f, f.deputy(), target), "remove " + target);
                assertThat(hasUserRole(f, target)).isTrue();
                assertThat(hasActiveMembership(f, target)).isTrue();
            }
            assertThat(assignmentsSnapshot(f)).isEqualTo(before);
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("ADMIN は割当を持つメンバーを除名できる（204）。割当も消える")
        void ADMINは割当持ちメンバーを除名できる(Scope scope) throws Exception {
            Fx f = fx.get(scope);
            for (long target : new long[] {f.delegatedDeputy(), f.plainDeputy()}) {
                assertThat(status(removeMember(f, f.admin(), target))).isEqualTo(204);
                assertThat(hasUserRole(f, target)).isFalse();
                assertThat(assignmentsOf(f, target)).isEmpty();
            }
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("回帰: 割当を持たない一般メンバー（GUEST 行）は DEPUTY_ADMIN が除名できる（204）")
        void 割当なしメンバーの除名は従来どおり(Scope scope) throws Exception {
            Fx f = fx.get(scope);
            // CMP-261225-1332（規則 B）: 別の DEPUTY_ADMIN の除名は 403 ROLE_022 になったため、成功の例は一般メンバーにする。
            // removeMember は user_roles 行を前提にする（在籍だけのメンバーは ROLE_001）ので、GUEST 行を持つ利用者を使う。
            long guest = newUser();
            MembershipTestHelper.insertUserRole(em, guest, "GUEST",
                    scope == Scope.TEAM ? f.scopeId() : null, scope == Scope.ORGANIZATION ? f.scopeId() : null);
            em.flush();
            em.clear();
            assertThat(status(removeMember(f, f.deputy(), guest))).isEqualTo(204);
            assertThat(hasUserRole(f, guest)).isFalse();
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("CMP-261225-1332（規則 B）: 割当を持たない別の DEPUTY_ADMIN の除名は 403 ROLE_022 で、ロール・在籍は残る")
        void 割当なしの別のDEPUTYの除名はROLE_022(Scope scope) throws Exception {
            Fx f = fx.get(scope);
            MvcResult r = removeMember(f, f.deputy(), f.deputy2());
            assertThat(status(r)).isEqualTo(403);
            assertThat(errorCode(r)).isEqualTo("ROLE_022");
            assertThat(hasUserRole(f, f.deputy2())).isTrue();
            assertThat(hasActiveMembership(f, f.deputy2())).isTrue();
        }
    }

    @Nested
    @DisplayName("AC7: 割当を持つメンバーのロール変更（降格・昇格）は ADMIN だけ")
    class ChangeRole {

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("DEPUTY_ADMIN による割当持ちメンバーの降格（DEPUTY_ADMIN→MEMBER）・昇格（MEMBER→DEPUTY_ADMIN）は 403 で、ロール・在籍区分・割当は変わらない")
        void DEPUTYによる割当持ちメンバーのロール変更は403(Scope scope) throws Exception {
            Fx f = fx.get(scope);
            List<String> before = assignmentsSnapshot(f);
            assertAssignedAdminOnly(changeRole(f, f.deputy(), f.plainDeputy(), "MEMBER"), "demote plainDeputy");
            assertAssignedAdminOnly(changeRole(f, f.deputy(), f.delegatedDeputy(), "MEMBER"), "demote delegatedDeputy");
            assertAssignedAdminOnly(changeRole(f, f.deputy(), f.groupedMember(), "DEPUTY_ADMIN"), "promote groupedMember");
            assertThat(userRoleName(f, f.plainDeputy())).isEqualTo("DEPUTY_ADMIN");
            assertThat(userRoleName(f, f.delegatedDeputy())).isEqualTo("DEPUTY_ADMIN");
            assertThat(userRoleName(f, f.groupedMember())).isNull();
            assertThat(activeRoleKind(f, f.groupedMember())).isEqualTo("MEMBER");
            assertThat(assignmentsSnapshot(f)).isEqualTo(before);
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("ADMIN は割当持ちメンバーの降格・昇格ができ、対象ロールに合わない割当は外れる")
        void ADMINは割当持ちメンバーのロールを変えられる(Scope scope) throws Exception {
            Fx f = fx.get(scope);
            assertThat(status(changeRole(f, f.admin(), f.plainDeputy(), "MEMBER"))).isEqualTo(200);
            assertThat(assignmentsOf(f, f.plainDeputy())).isEmpty();
            assertThat(status(changeRole(f, f.admin(), f.groupedMember(), "DEPUTY_ADMIN"))).isEqualTo(200);
            assertThat(userRoleName(f, f.groupedMember())).isEqualTo("DEPUTY_ADMIN");
            assertThat(assignmentsOf(f, f.groupedMember())).isEmpty();
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("Codex 3 回目 1: 在籍だけ（user_roles 行なし）で割当を持つメンバーへの DEPUTY_ADMIN による assignRole は ROLE_021 で、ロール・割当は変わらない")
        void 在籍だけの割当持ちメンバーへのassignRoleはADMIN専用(Scope scope) {
            Fx f = fx.get(scope);
            assertThat(userRoleName(f, f.groupedMember())).as("前提: user_roles 行が無い").isNull();
            List<String> before = assignmentsSnapshot(f);
            for (String role : List.of("DEPUTY_ADMIN", "MEMBER")) {
                assertThatThrownBy(() -> roleService.assignRole(
                        f.scopeId(), f.scopeType(), f.groupedMember(), roleId(role), f.deputy()))
                        .as(role)
                        .isInstanceOf(com.mannschaft.app.common.BusinessException.class)
                        .extracting(e -> ((com.mannschaft.app.common.BusinessException) e).getErrorCode().getCode())
                        .isEqualTo("ROLE_021");
            }
            em.flush();
            assertThat(userRoleName(f, f.groupedMember())).isNull();
            assertThat(assignmentsSnapshot(f)).isEqualTo(before);
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("Codex 3 回目 1 の回帰: 在籍だけで割当を持たないメンバーへの assignRole は DEPUTY_ADMIN でもできる")
        void 在籍だけの割当なしメンバーへのassignRoleは従来どおり(Scope scope) {
            Fx f = fx.get(scope);
            roleService.assignRole(f.scopeId(), f.scopeType(), f.member2(), roleId("DEPUTY_ADMIN"), f.deputy());
            em.flush();
            assertThat(userRoleName(f, f.member2())).isEqualTo("DEPUTY_ADMIN");
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("回帰: 割当を持たない一般メンバーの昇格（MEMBER→DEPUTY_ADMIN）・降格（自分が昇格させた人ではない GUEST→MEMBER）は DEPUTY_ADMIN でもできる（200）")
        void 割当なしメンバーのロール変更は従来どおり(Scope scope) throws Exception {
            Fx f = fx.get(scope);
            // CMP-261225-1332（規則 B）: 別の DEPUTY_ADMIN の降格は 403 ROLE_022 になったため、降格の成功の例は一般メンバーにする。
            assertThat(status(changeRole(f, f.deputy(), f.member(), "GUEST"))).isEqualTo(200);
            assertThat(userRoleName(f, f.member())).isEqualTo("GUEST");
            assertThat(status(changeRole(f, f.deputy(), f.member(), "MEMBER"))).isEqualTo(200);
            assertThat(activeRoleKind(f, f.member())).isEqualTo("MEMBER");
            // MEMBER→DEPUTY_ADMIN の昇格の成功は残す（別の戦役 CMP-261212-1112 の範囲）
            assertThat(status(changeRole(f, f.deputy(), f.member2(), "DEPUTY_ADMIN"))).isEqualTo(200);
            assertThat(userRoleName(f, f.member2())).isEqualTo("DEPUTY_ADMIN");
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("CMP-261225-1332（規則 B）: 割当を持たない別の DEPUTY_ADMIN の降格は 403 ROLE_022 で、ロール・在籍区分は変わらない")
        void 割当なしの別のDEPUTYの降格はROLE_022(Scope scope) throws Exception {
            Fx f = fx.get(scope);
            MvcResult r = changeRole(f, f.deputy(), f.deputy2(), "MEMBER");
            assertThat(status(r)).isEqualTo(403);
            assertThat(errorCode(r)).isEqualTo("ROLE_022");
            assertThat(userRoleName(f, f.deputy2())).isEqualTo("DEPUTY_ADMIN");
            assertThat(activeRoleKind(f, f.deputy2())).isEqualTo("MEMBER");
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("割当と無関係の 403（DEPUTY_ADMIN による割当なしメンバーの ADMIN 昇格）は ROLE_021 にしない")
        void 割当と無関係の403はROLE_021にしない(Scope scope) throws Exception {
            Fx f = fx.get(scope);
            MvcResult r = changeRole(f, f.deputy(), f.member2(), "ADMIN");
            assertThat(status(r)).isEqualTo(403);
            assertThat(errorCode(r)).isNotEqualTo("ROLE_021");
            assertThat(userRoleName(f, f.member2())).isNull();
        }
    }

    @Nested
    @DisplayName("AC9: ブロックは除名と同じ扱い（割当持ちは ADMIN だけ）で、ブロック時に当該スコープの割当を消す")
    class Block {

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("DEPUTY_ADMIN が割当持ちメンバーをブロックすると 403 で、ブロック行は作られず在籍・割当は残る")
        void DEPUTYによる割当持ちメンバーのブロックは403(Scope scope) throws Exception {
            Fx f = fx.get(scope);
            List<String> before = assignmentsSnapshot(f);
            assertAssignedAdminOnly(block(f, f.deputy(), f.groupedMember()), "block groupedMember");
            assertThat(blocked(f, f.groupedMember())).isFalse();
            assertThat(hasActiveMembership(f, f.groupedMember())).isTrue();
            assertThat(assignmentsSnapshot(f)).isEqualTo(before);
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("SYSTEM_ADMIN 単独（所属なし）が割当持ちメンバーをブロックすると、他テナントの ADMIN と同じ 403 COMMON_002 で状態は変わらない"
                + "（手前の checkAdminOrAbove で止まり、割当の判定に届かない）")
        void SYSTEM_ADMIN単独のブロックは部外者と同じ(Scope scope) throws Exception {
            Fx f = fx.get(scope);
            List<String> before = assignmentsSnapshot(f);
            for (long actor : new long[] {sysOnly, f.otherAdmin()}) {
                assertForbidden(block(f, actor, f.groupedMember()), "block actor=" + actor);
            }
            assertThat(blocked(f, f.groupedMember())).isFalse();
            assertThat(hasActiveMembership(f, f.groupedMember())).isTrue();
            assertThat(assignmentsSnapshot(f)).isEqualTo(before);
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("回帰: 割当を持たないメンバーは DEPUTY_ADMIN がブロックできる（201）")
        void 割当なしメンバーのブロックは従来どおり(Scope scope) throws Exception {
            Fx f = fx.get(scope);
            assertThat(status(block(f, f.deputy(), f.member2()))).isEqualTo(201);
            assertThat(blocked(f, f.member2())).isTrue();
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("ADMIN が割当持ちメンバーをブロックすると割当が消え、解除・再加入しても割当と権限は戻らない")
        void ADMINのブロックで割当が消え再加入で戻らない(Scope scope) throws Exception {
            Fx f = fx.get(scope);
            assertThat(myPermissions(f, f.groupedMember())).as("前提: グループ経由の権限を持つ").contains(plainPerm);
            assertThat(status(block(f, f.admin(), f.groupedMember()))).isEqualTo(201);
            assertThat(blocked(f, f.groupedMember())).isTrue();
            assertThat(assignmentsOf(f, f.groupedMember())).as("ブロックで当該スコープの割当を消す").isEmpty();

            assertThat(status(unblock(f, f.admin(), f.groupedMember()))).isEqualTo(204);
            assertThat(blocked(f, f.groupedMember())).isFalse();
            // 再加入（招待の受諾等と同じく、在籍が無ければ MEMBER として在籍を作り直す）
            if (activeRoleKind(f, f.groupedMember()) == null) {
                // ブロックで終えた在籍は setUp と同じ秒に作られていることがある。再加入の行と同じ (user, scope, joined_at)
                // にならないよう、加入・脱退の時刻を過去へずらす（本番の一意索引 uq_memberships_history。CMP-261226-2306）。
                em.createNativeQuery("UPDATE memberships SET joined_at = joined_at - INTERVAL 1 MINUTE, "
                                + "left_at = left_at - INTERVAL 1 MINUTE "
                                + "WHERE user_id = :u AND scope_type = :t AND scope_id = :s AND left_at IS NOT NULL")
                        .setParameter("u", f.groupedMember()).setParameter("t", f.scopeType())
                        .setParameter("s", f.scopeId()).executeUpdate();
                join(f.groupedMember(), f.scope(), f.scopeId(), null);
            }
            assertThat(assignmentsOf(f, f.groupedMember())).as("再加入で古い割当は戻らない").isEmpty();
            assertThat(myPermissions(f, f.groupedMember())).doesNotContain(plainPerm);
        }

        /**
         * 有効な在籍が無く user_roles だけがある対象。在籍の終了（MembershipService#leave）は在籍が無いと走らず、
         * そこからの割当の掃除も起きないため、BlockService 自身の割当削除が効くことをこのケースで固定する。
         */
        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("在籍が無く user_roles だけを持つ対象でも、ADMIN のブロックで当該スコープの割当が消える")
        void 在籍の無いロール保持者もブロックで割当が消える(Scope scope) throws Exception {
            Fx f = fx.get(scope);
            long roleOnly = newUser();
            // user_roles に張れるのは権限ロール（ADMIN/DEPUTY_ADMIN）だけ。在籍（memberships）は作らない
            MembershipTestHelper.insertUserRole(em, roleOnly, "DEPUTY_ADMIN",
                    scope == Scope.TEAM ? f.scopeId() : null, scope == Scope.ORGANIZATION ? f.scopeId() : null);
            insertAssignment(roleOnly, f.plainGroup(), f.admin());
            em.flush();
            em.clear();
            assertThat(hasActiveMembership(f, roleOnly)).as("前提: 有効な在籍が無い").isFalse();
            assertThat(assignmentsOf(f, roleOnly)).as("前提: 割当を持つ").isNotEmpty();

            assertThat(status(block(f, f.admin(), roleOnly))).isEqualTo(201);
            assertThat(blocked(f, roleOnly)).isTrue();
            assertThat(hasUserRole(f, roleOnly)).isFalse();
            assertThat(assignmentsOf(f, roleOnly)).as("在籍の終了を経ない経路でもブロックで割当を消す").isEmpty();
        }
    }

    // =====================================================================
    // AC8: 番人（権限名に依存しない）
    // =====================================================================

    @Nested
    @DisplayName("AC8: 新しい権限を足しても穴が開かない（権限名に依存しない判定）")
    class Sentinel {

        @Test
        @DisplayName("カタログの全権限と新しく足した権限のそれぞれで、DEPUTY_ADMIN のグループ作成は 403（ADMIN は 201）")
        void カタログ全権限でDEPUTYの作成は403() throws Exception {
            Fx f = fx.get(Scope.TEAM);
            String fresh = "IT1354_NEW_" + sfx;
            ensurePermission(fresh, false);
            em.flush();
            em.clear();
            MvcResult catalog = call(get("/api/v1/permissions").param("scopeType", "TEAM")
                    .param("scopeId", String.valueOf(f.scopeId())), f.admin());
            assertThat(status(catalog)).isEqualTo(200);
            int n = 0;
            boolean sawFresh = false;
            List<String> before = groupsSnapshot(f);
            for (JsonNode item : json(catalog).get("data")) {
                long id = item.get("id").asLong();
                String role = item.get("assignableTargetRoles").get(0).asText();
                sawFresh |= fresh.equals(item.get("name").asText());
                for (long deputy : new long[] {f.deputy(), f.delegatedDeputy()}) {
                    assertForbidden(create(f, deputy, role, List.of(id)), "perm=" + item.get("name") + " #" + n++);
                }
            }
            assertThat(sawFresh).as("新しく足した権限がカタログに出る").isTrue();
            assertThat(groupsSnapshot(f)).isEqualTo(before);
            assertThat(status(create(f, f.admin(), "DEPUTY_ADMIN", List.of(permissionId(fresh))))).isEqualTo(201);
        }

        @Test
        @DisplayName("新しく足した権限だけのグループでも、割当を持つメンバーの DEPUTY_ADMIN による除名・降格は 403（権限名に依存しない）")
        void 新しい権限も委譲権限として扱う() throws Exception {
            Fx f = fx.get(Scope.TEAM);
            String fresh = "IT1354_NEW2_" + sfx;
            ensurePermission(fresh, false);
            long group = insertGroup(Scope.TEAM, f.scopeId(), "DEPUTY_ADMIN", "新権限-" + sfx, f.admin(),
                    List.of(permissionId(fresh)));
            insertAssignment(f.deputy2(), group, f.admin());
            em.flush();
            em.clear();
            assertAssignedAdminOnly(removeMember(f, f.deputy(), f.deputy2()), "remove fresh");
            assertThat(hasUserRole(f, f.deputy2())).isTrue();
            long memberRoleId = ((Number) em.createNativeQuery("SELECT id FROM roles WHERE name = 'MEMBER'")
                    .getSingleResult()).longValue();
            MvcResult demote = call(patch(f.base() + "/members/{u}/role", f.deputy2())
                    .contentType(MediaType.APPLICATION_JSON).content(body(Map.of("roleId", memberRoleId))), f.deputy());
            assertAssignedAdminOnly(demote, "demote fresh");
            assertThat(assignmentsSnapshot(f)).contains(f.deputy2() + ":" + group);
        }
    }
}
