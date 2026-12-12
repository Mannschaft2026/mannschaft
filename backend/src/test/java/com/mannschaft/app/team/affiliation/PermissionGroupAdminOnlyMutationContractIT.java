package com.mannschaft.app.team.affiliation;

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
                      long delegatedGroup, long plainGroup, long memberGroup) {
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

        List<Long> delegatedIds = DELEGATED.stream().map(this::permissionId).toList();
        long delegatedGroup = insertGroup(scope, scopeId, "DEPUTY_ADMIN", "委譲-" + sfx, admin, delegatedIds);
        long plainGroup = insertGroup(scope, scopeId, "DEPUTY_ADMIN", "既定-" + sfx, admin,
                List.of(permissionId(plainPerm)));
        long memberGroup = insertGroup(scope, scopeId, "MEMBER", "メンバー-" + sfx, admin,
                List.of(permissionId(plainPerm)));
        insertAssignment(delegatedDeputy, delegatedGroup, admin);
        insertAssignment(plainDeputy, plainGroup, admin);
        return new Fx(scope, scopeId, base, admin, deputy, delegatedDeputy, deputy2, plainDeputy, member, supporter,
                otherAdmin, delegatedGroup, plainGroup, memberGroup);
    }

    // =====================================================================
    // フィクスチャの道具
    // =====================================================================

    /** roles の seed（SUPPORTER・SYSTEM_ADMIN も使う）。 */
    private static final class RoleSeed {
        static void ensure(jakarta.persistence.EntityManager em) {
            for (String role : List.of("SYSTEM_ADMIN", "ADMIN", "DEPUTY_ADMIN", "MEMBER", "SUPPORTER")) {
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
        return call(patch(f.base() + "/permission-groups/{id}", groupId).contentType(MediaType.APPLICATION_JSON)
                .content(body(Map.of("name", "upd-" + System.nanoTime(), "targetRole", targetRole,
                        "permissionIds", permissionIds))), actor);
    }

    private MvcResult adminUpdate(long actor, long groupId, List<Long> permissionIds) throws Exception {
        return call(put("/api/v1/admin/permission-groups/{id}", groupId).contentType(MediaType.APPLICATION_JSON)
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
    // AC6: 除名
    // =====================================================================

    @Nested
    @DisplayName("AC6: 委譲権限を含むグループを持つメンバーの除名は ADMIN だけ（ロール変更の降格と同じ条件）")
    class RemoveMember {

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("DEPUTY_ADMIN が委譲済みメンバーを除名すると 403 で、在籍・ロール・割当は残る")
        void DEPUTYによる委譲済みメンバーの除名は403(Scope scope) throws Exception {
            Fx f = fx.get(scope);
            List<String> before = assignmentsSnapshot(f);
            assertForbidden(removeMember(f, f.deputy(), f.delegatedDeputy()), "remove delegated");
            assertThat(hasUserRole(f, f.delegatedDeputy())).isTrue();
            assertThat(hasActiveMembership(f, f.delegatedDeputy())).isTrue();
            assertThat(assignmentsSnapshot(f)).isEqualTo(before);
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("ADMIN は委譲済みメンバーを除名できる（204）")
        void ADMINは委譲済みメンバーを除名できる(Scope scope) throws Exception {
            Fx f = fx.get(scope);
            assertThat(status(removeMember(f, f.admin(), f.delegatedDeputy()))).isEqualTo(204);
            assertThat(hasUserRole(f, f.delegatedDeputy())).isFalse();
            assertThat(assignmentsSnapshot(f)).noneMatch(s -> s.startsWith(f.delegatedDeputy() + ":"));
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("回帰: 委譲権限グループを持たないメンバー（グループ無し・既定権限だけのグループ）は DEPUTY_ADMIN が除名できる（204）")
        void 委譲なしメンバーの除名は従来どおり(Scope scope) throws Exception {
            Fx f = fx.get(scope);
            assertThat(status(removeMember(f, f.deputy(), f.deputy2()))).isEqualTo(204);
            assertThat(hasUserRole(f, f.deputy2())).isFalse();
            assertThat(status(removeMember(f, f.deputy(), f.plainDeputy()))).isEqualTo(204);
            assertThat(hasUserRole(f, f.plainDeputy())).isFalse();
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
        @DisplayName("新しく足した権限（DEPUTY_ADMIN の既定に無い）を含むグループを持つメンバーの、DEPUTY_ADMIN による除名・降格は 403")
        void 新しい権限も委譲権限として扱う() throws Exception {
            Fx f = fx.get(Scope.TEAM);
            String fresh = "IT1354_NEW2_" + sfx;
            ensurePermission(fresh, false);
            long group = insertGroup(Scope.TEAM, f.scopeId(), "DEPUTY_ADMIN", "新権限-" + sfx, f.admin(),
                    List.of(permissionId(fresh)));
            insertAssignment(f.deputy2(), group, f.admin());
            em.flush();
            em.clear();
            assertForbidden(removeMember(f, f.deputy(), f.deputy2()), "remove fresh");
            assertThat(hasUserRole(f, f.deputy2())).isTrue();
            long memberRoleId = ((Number) em.createNativeQuery("SELECT id FROM roles WHERE name = 'MEMBER'")
                    .getSingleResult()).longValue();
            MvcResult demote = call(patch(f.base() + "/members/{u}/role", f.deputy2())
                    .contentType(MediaType.APPLICATION_JSON).content(body(Map.of("roleId", memberRoleId))), f.deputy());
            assertForbidden(demote, "demote fresh");
            assertThat(assignmentsSnapshot(f)).contains(f.deputy2() + ":" + group);
        }
    }
}
