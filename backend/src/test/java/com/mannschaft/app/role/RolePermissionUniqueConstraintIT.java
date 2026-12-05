package com.mannschaft.app.role;

import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.PersistenceException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * role_permissions の (role_id, permission_id) 一意制約が test プロファイルの schema にも在ることを保証する。
 *
 * <p>本番 schema は Flyway {@code V2.005__create_role_permissions_table.sql} の
 * {@code uq_role_permissions UNIQUE (role_id, permission_id)} で重複を拒むが、test プロファイルは
 * Flyway 無効・schema は Entity 由来（ddl-auto）のため、Entity に一意制約の宣言が無いと重複行が入る。
 * 重複行があると {@code MemberDefaultPermissionService#memberCeilingDefaults} の {@code Collectors.toMap} が
 * {@code IllegalStateException: Duplicate key} を投げ、{@code GET /api/v1/admin/member-permissions} が 500 になる。
 * 先行クラスが is_default=0 の天井行を commit して残し、後続クラスが
 * {@code INSERT ... ON DUPLICATE KEY UPDATE is_default = 1} で天井を用意する順序で、
 * {@code AdminScopeControllersAuthzContractIT} の AC-4 が CI で 500 になった（2026-12-05）。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("role_permissions の一意制約（test schema と本番 schema の一致）")
class RolePermissionUniqueConstraintIT extends AbstractMySqlIntegrationTest {

    private static final List<String> DEFAULT_PERMISSIONS = List.of("MANAGE_SCHEDULES", "MANAGE_FILES", "MANAGE_POSTS");

    @Autowired
    private MockMvc mockMvc;
    @PersistenceContext
    private EntityManager em;

    private Long memberRoleId;

    @BeforeEach
    void setUp() {
        RoleSeedSupport.ensureCanonical(em, "MEMBER");
        memberRoleId = ((Number) em.createNativeQuery("SELECT id FROM roles WHERE name = 'MEMBER'")
                .getSingleResult()).longValue();
        for (String name : DEFAULT_PERMISSIONS) {
            em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                            + "VALUES (:n, :n, 'TEAM', NOW(6), NOW(6)) ON DUPLICATE KEY UPDATE updated_at = NOW(6)")
                    .setParameter("n", name).executeUpdate();
        }
        // 他クラスが commit した行に左右されないよう、MEMBER の既定3権限の天井をこのテスト TX 内で作り直す。
        em.createNativeQuery("DELETE rp FROM role_permissions rp JOIN permissions p ON p.id = rp.permission_id "
                        + "WHERE rp.role_id = :r AND p.name IN (:names)")
                .setParameter("r", memberRoleId).setParameter("names", DEFAULT_PERMISSIONS).executeUpdate();
    }

    @Test
    @DisplayName("同じ (role_id, permission_id) の2行目は一意制約で拒否される")
    void duplicateRolePermissionIsRejected() {
        Long permissionId = permissionId("MANAGE_SCHEDULES");
        insertRolePermission(permissionId, 0);
        assertThatThrownBy(() -> insertRolePermission(permissionId, 1))
                .isInstanceOf(PersistenceException.class);
    }

    @Test
    @DisplayName("is_default=0 の天井行がある状態で ON DUPLICATE KEY UPDATE しても1行のままで、"
            + "GET member-permissions は 200（500 にならない）")
    void upsertOverExistingCeilingKeepsSingleRowAndGetSucceeds() throws Exception {
        // 先行クラスが残す状態（is_default=0 の天井）を再現する。
        for (String name : DEFAULT_PERMISSIONS) {
            insertRolePermission(permissionId(name), 0);
        }
        // 後続クラスの天井用意（AdminScopeControllersAuthzContractIT と同じ upsert）。
        for (String name : DEFAULT_PERMISSIONS) {
            em.createNativeQuery("INSERT INTO role_permissions (role_id, permission_id, is_default, created_at) "
                            + "VALUES (:r, :p, 1, NOW(6)) ON DUPLICATE KEY UPDATE is_default = 1")
                    .setParameter("r", memberRoleId).setParameter("p", permissionId(name)).executeUpdate();
        }
        Number rows = (Number) em.createNativeQuery("SELECT COUNT(*) FROM role_permissions rp "
                        + "JOIN permissions p ON p.id = rp.permission_id WHERE rp.role_id = :r AND p.name IN (:names)")
                .setParameter("r", memberRoleId).setParameter("names", DEFAULT_PERMISSIONS).getSingleResult();
        assertThat(rows.longValue()).as("天井は権限ごとに1行").isEqualTo(DEFAULT_PERMISSIONS.size());

        Long teamId = insertTeam();
        long adminId = 940300101L;
        MembershipTestHelper.insertActiveUser(em, adminId);
        MembershipTestHelper.insertMembership(em, adminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
        em.flush();
        em.clear();

        mockMvc.perform(get("/api/v1/admin/member-permissions")
                        .param("scopeType", "TEAM").param("scopeId", teamId.toString())
                        .with(authentication(new UsernamePasswordAuthenticationToken(
                                Long.toString(adminId), null, List.of()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.permissions[0].name").value("MANAGE_SCHEDULES"))
                .andExpect(jsonPath("$.data.permissions[0].enabled").value(true))
                .andExpect(jsonPath("$.data.permissions[0].inherited").value(true));
    }

    private void insertRolePermission(Long permissionId, int isDefault) {
        em.createNativeQuery("INSERT INTO role_permissions (role_id, permission_id, is_default, created_at) "
                        + "VALUES (:r, :p, :d, NOW(6))")
                .setParameter("r", memberRoleId).setParameter("p", permissionId).setParameter("d", isDefault)
                .executeUpdate();
    }

    private Long permissionId(String name) {
        return ((Number) em.createNativeQuery("SELECT id FROM permissions WHERE name = :n")
                .setParameter("n", name).getSingleResult()).longValue();
    }

    private Long insertTeam() {
        em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                        + "created_at, updated_at) VALUES ('RP一意 チーム', 'PUBLIC', 1, 0, 0, "
                        + "CONCAT('rpu-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult()).longValue();
    }
}
