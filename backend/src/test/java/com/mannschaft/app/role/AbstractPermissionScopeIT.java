package com.mannschaft.app.role;

import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.admin.entity.FeatureFlagEntity;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.role.entity.TeamRolePermissionEntity;
import com.mannschaft.app.role.repository.TeamRolePermissionRepository;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;

/**
 * 陣 A4-7 T3a（権限の閉鎖と表示版の照合）の IT が共有する準備と補助。
 *
 * <p>テストの既定は開放（全体リスナー）。閉鎖は {@link ExtendedScopeClosed} 札か、テストの途中で {@link #setOpen(boolean)}
 * （GET と PUT の間に開閉が変わる場面）で作る。test プロファイルは Flyway を流さないので、使う権限・ロールの行は自分で置く。</p>
 */
public abstract class AbstractPermissionScopeIT extends AbstractMySqlIntegrationTest {

    protected static final String HEADER = "X-Extended-Scope-View";

    @Autowired
    protected MockMvc mockMvc;
    @Autowired
    protected FeatureFlagRepository featureFlagRepository;
    @Autowired
    protected CacheManager cacheManager;
    @Autowired
    protected TeamRolePermissionRepository teamRolePermissionRepository;
    @PersistenceContext
    protected EntityManager em;

    // ── 開閉 ──

    /** テストの途中で開閉を切り替える（閉鎖キーの行を書き、featureFlags キャッシュを落とす）。 */
    protected void setOpen(boolean open) {
        FeatureFlagEntity flag = featureFlagRepository.findByFlagKey(ExtendedScopeClosed.CLOSURE_KEY).orElseThrow();
        flag.updateFlag(open, null);
        featureFlagRepository.saveAndFlush(flag);
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    // ── 準備 ──

    protected Long team(String slug) {
        return TeamOrgFixtureHelper.insertTeam(em, "A47T3a " + slug, slug);
    }

    protected Long organization(String slug) {
        return TeamOrgFixtureHelper.insertOrganization(em, "A47T3a " + slug, slug);
    }

    protected Long user(long id) {
        MembershipTestHelper.insertActiveUser(em, id);
        return id;
    }

    /** スコープの ADMIN（在籍＋user_roles）。 */
    protected Long admin(long id, ScopeType scopeType, Long scopeId) {
        user(id);
        MembershipTestHelper.insertMembership(em, id, scopeType, scopeId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, id, "ADMIN",
                scopeType == ScopeType.TEAM ? scopeId : null, scopeType == ScopeType.ORGANIZATION ? scopeId : null);
        return id;
    }

    /** スコープの DEPUTY_ADMIN（在籍＋user_roles）。 */
    protected Long deputy(long id, ScopeType scopeType, Long scopeId) {
        user(id);
        MembershipTestHelper.insertMembership(em, id, scopeType, scopeId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, id, "DEPUTY_ADMIN",
                scopeType == ScopeType.TEAM ? scopeId : null, scopeType == ScopeType.ORGANIZATION ? scopeId : null);
        return id;
    }

    /** スコープの一般メンバー（在籍だけ）。 */
    protected Long member(long id, ScopeType scopeType, Long scopeId) {
        user(id);
        MembershipTestHelper.insertMembership(em, id, scopeType, scopeId, RoleKind.MEMBER);
        return id;
    }

    /** 権限の行を（無ければ）作り、ID を返す。分類は TEAM（権限グループに含められる）。 */
    protected Long permission(String name) {
        em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                        + "SELECT :n, :n, 'TEAM', NOW(6), NOW(6) FROM DUAL "
                        + "WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = :n)")
                .setParameter("n", name).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM permissions WHERE name = :n")
                .setParameter("n", name).getSingleResult()).longValue();
    }

    protected Long roleId(String name) {
        RoleSeedSupport.ensureCanonical(em, name);
        return ((Number) em.createNativeQuery("SELECT id FROM roles WHERE name = :n")
                .setParameter("n", name).getSingleResult()).longValue();
    }

    /** MEMBER の上限（role_permissions）に権限を置く。{@code isDefault} は既定で有効か。 */
    protected void memberCeiling(String permissionName, boolean isDefault) {
        Long memberRoleId = roleId("MEMBER");
        Long pid = permission(permissionName);
        em.createNativeQuery("INSERT INTO role_permissions (role_id, permission_id, is_default, created_at) "
                        + "SELECT :r, :p, :d, NOW(6) FROM DUAL WHERE NOT EXISTS "
                        + "(SELECT 1 FROM role_permissions WHERE role_id = :r AND permission_id = :p)")
                .setParameter("r", memberRoleId).setParameter("p", pid).setParameter("d", isDefault)
                .executeUpdate();
        em.createNativeQuery("UPDATE role_permissions SET is_default = :d WHERE role_id = :r AND permission_id = :p")
                .setParameter("r", memberRoleId).setParameter("p", pid).setParameter("d", isDefault)
                .executeUpdate();
    }

    /** スコープの MEMBER 既定権限の上書き（team_role_permissions）を置く。 */
    protected void memberDefaultOverride(String scopeType, Long scopeId, String permissionName, boolean enabled) {
        java.time.Instant now = java.time.Instant.parse("2026-01-02T03:04:05Z");
        teamRolePermissionRepository.saveAndFlush(TeamRolePermissionEntity.builder()
                .scopeType(scopeType).scopeId(scopeId).roleId(roleId("MEMBER"))
                .permissionId(permission(permissionName)).isEnabled(enabled)
                .createdAt(now).updatedAt(now).build());
    }

    /** スコープの MEMBER 既定権限の上書き行（権限名 → "有効/更新時刻"）。行の不変を見るための指紋。 */
    protected java.util.Map<String, String> memberDefaultRows(String scopeType, Long scopeId) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery("SELECT p.name, trp.is_enabled, trp.updated_at FROM team_role_permissions trp "
                        + "JOIN permissions p ON p.id = trp.permission_id WHERE trp.scope_type = :st AND trp.scope_id = :sid")
                .setParameter("st", scopeType).setParameter("sid", scopeId).getResultList();
        java.util.Map<String, String> result = new java.util.TreeMap<>();
        for (Object[] r : rows) {
            result.put(r[0].toString(), r[1] + "/" + r[2]);
        }
        return result;
    }

    /** 権限グループを直接作る（閉鎖前から保存されていた紐付けの再現）。 */
    protected Long group(ScopeType scopeType, Long scopeId, String name, String targetRole, String... permissionNames) {
        em.createNativeQuery("INSERT INTO permission_groups (team_id, organization_id, name, target_role, created_by, "
                        + "created_at, updated_at) VALUES (:tid, :oid, :n, :tr, NULL, NOW(6), NOW(6))")
                .setParameter("tid", scopeType == ScopeType.TEAM ? scopeId : null)
                .setParameter("oid", scopeType == ScopeType.ORGANIZATION ? scopeId : null)
                .setParameter("n", name).setParameter("tr", targetRole).executeUpdate();
        Long groupId = ((Number) em.createNativeQuery("SELECT MAX(id) FROM permission_groups WHERE name = :n")
                .setParameter("n", name).getSingleResult()).longValue();
        for (String permissionName : permissionNames) {
            em.createNativeQuery("INSERT INTO permission_group_permissions (group_id, permission_id, created_at) "
                            + "VALUES (:g, :p, NOW(6))")
                    .setParameter("g", groupId).setParameter("p", permission(permissionName)).executeUpdate();
        }
        return groupId;
    }

    /** 割当を直接作る（閉鎖前から保存されていた割当の再現）。 */
    protected void assign(Long userId, Long groupId, Long assignedBy) {
        em.createNativeQuery("INSERT INTO user_permission_groups (user_id, group_id, assigned_by, created_at) "
                        + "VALUES (:u, :g, :a, '2026-01-02 03:04:05')")
                .setParameter("u", userId).setParameter("g", groupId).setParameter("a", assignedBy).executeUpdate();
    }

    protected void flushAndClear() {
        em.flush();
        em.clear();
    }

    // ── 照会 ──

    /** グループの権限名（昇順）。 */
    protected List<String> groupPermissionNames(Long groupId) {
        @SuppressWarnings("unchecked")
        List<Object> rows = em.createNativeQuery("SELECT p.name FROM permission_group_permissions pgp "
                        + "JOIN permissions p ON p.id = pgp.permission_id WHERE pgp.group_id = :g ORDER BY p.name")
                .setParameter("g", groupId).getResultList();
        return rows.stream().map(Object::toString).toList();
    }

    /** ユーザーの割当（"groupId/assignedBy/createdAt" の昇順）。行の変化と重複を見るための指紋。 */
    protected List<String> assignmentRows(Long userId) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = em.createNativeQuery("SELECT group_id, assigned_by, created_at, id "
                        + "FROM user_permission_groups WHERE user_id = :u ORDER BY group_id, id")
                .setParameter("u", userId).getResultList();
        return rows.stream().map(r -> r[0] + "/" + r[1] + "/" + r[2] + "/" + r[3]).toList();
    }

    protected List<Long> assignedGroupIds(Long userId) {
        @SuppressWarnings("unchecked")
        List<Object> rows = em.createNativeQuery("SELECT group_id FROM user_permission_groups WHERE user_id = :u "
                        + "ORDER BY group_id").setParameter("u", userId).getResultList();
        return rows.stream().map(r -> ((Number) r).longValue()).toList();
    }

    protected String targetRoleOf(Long groupId) {
        return em.createNativeQuery("SELECT target_role FROM permission_groups WHERE id = :g")
                .setParameter("g", groupId).getSingleResult().toString();
    }

    protected long countGroups(String scopeColumn, Long scopeId) {
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM permission_groups WHERE " + scopeColumn + " = :s")
                .setParameter("s", scopeId).getSingleResult()).longValue();
    }

    // ── HTTP ──

    protected static RequestPostProcessor as(Long userId) {
        return authentication(new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    protected static String errorCode(MvcResult result) throws Exception {
        return JsonPath.read(result.getResponse().getContentAsString(), "$.error.code");
    }

    protected static String ids(Long... ids) {
        return Arrays.stream(ids).map(String::valueOf).collect(Collectors.joining(","));
    }

    protected static String groupJson(String name, String targetRole, Long... permissionIds) {
        return "{\"name\":\"" + name + "\",\"targetRole\":\"" + targetRole + "\",\"permissionIds\":[" + ids(permissionIds) + "]}";
    }
}
