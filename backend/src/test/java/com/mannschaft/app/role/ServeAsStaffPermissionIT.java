package com.mannschaft.app.role;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.role.dto.UserPermissionGroupAssignRequest;
import com.mannschaft.app.role.service.PermissionGroupService;
import com.mannschaft.app.role.service.RoleService;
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
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261216-1048: 担当スタッフの権限（SERVE_AS_STAFF）と、実効権限・{@code hasPermission}・担当者の判定の関係を
 * 実 MySQL と実サービス（権限グループの割当・実効権限の解決・門の担当者判定）で固定する。
 *
 * <ul>
 *   <li><b>AC1-7</b>: MEMBER に一致するグループを割り当てると、実効権限は MEMBER の既定からグループの権限（和集合）に
 *       切り替わる（既存仕様。規則は変えない）。最後のグループを外すと既定に戻り、担当者の判定は即座に偽になる。</li>
 *   <li><b>AC1-8</b>: 担当者の判定は {@code hasPermission(SERVE_AS_STAFF)} と同じではない（権限なしの DEPUTY_ADMIN は担当者・
 *       組織の MEMBER 向けグループはチームの担当資格にならない・降格後に残った DEPUTY 向けグループは数えない・
 *       複数グループでも候補には 1 回だけ）。</li>
 * </ul>
 *
 * <p>test プロファイルは {@code ddl-auto=create}（Flyway 無効）なので、V308 相当の権限カタログ（SERVE_AS_STAFF と ADMIN への
 * 既定付与）と MEMBER の既定権限（V2.016 の一部）を本テストで投入する。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261216-1048 担当スタッフの権限と実効権限・hasPermission・担当者の判定")
class ServeAsStaffPermissionIT extends AbstractMySqlIntegrationTest {

    private static final String SERVE_AS_STAFF = "SERVE_AS_STAFF";
    private static final String MEMBER_DEFAULT = "MANAGE_POSTS";
    private static final String OTHER = "MANAGE_FILES";
    private static final String TEAM = "TEAM";

    @Autowired private RoleService roleService;
    @Autowired private PermissionGroupService permissionGroupService;
    @Autowired private ScopeContentAccessGate gate;

    @PersistenceContext private EntityManager em;

    private Long teamId;
    private Long orgId;
    private Long admin;

    @BeforeEach
    void setUp() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        teamId = insertTeam("SASPERM " + suffix);
        orgId = insertOrganization("SASPERM O " + suffix);
        for (String name : List.of(SERVE_AS_STAFF, MEMBER_DEFAULT, OTHER)) {
            ensurePermission(name);
        }
        grantRoleDefault("ADMIN", SERVE_AS_STAFF);
        grantRoleDefault("MEMBER", MEMBER_DEFAULT);
        admin = insertUser("sasperm-admin");
        MembershipTestHelper.insertMembership(em, admin, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, admin, "ADMIN", teamId, null);
        em.flush();
        em.clear();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC1-7 実効権限の変化
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC1-7: グループなし→既定／SERVE_AS_STAFF だけのグループ→{SERVE_AS_STAFF}／2 グループ→和集合／1 つ外す→担当者のまま／最後を外す→既定に戻り担当者でない")
    void effectivePermissionsFollowMemberGroups() {
        Long member = insertUser("sasperm-member");
        MembershipTestHelper.insertMembership(em, member, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        Long staffOnly = MembershipTestHelper.assignPermissionGroup(em, null, teamId, null, "MEMBER", SERVE_AS_STAFF);
        Long staffAndFiles = MembershipTestHelper.assignPermissionGroup(em, null, teamId, null, "MEMBER",
                SERVE_AS_STAFF, OTHER);
        em.flush();
        em.clear();

        // グループなし: MEMBER の既定。担当者になれない
        assertThat(effective(member)).as("グループなし").containsExactly(MEMBER_DEFAULT);
        assertThat(gate.isActiveTeamStaff(member, teamId)).as("グループなし: 担当者").isFalse();

        // SERVE_AS_STAFF だけのグループを最初に割り当てる: 既定の権限は外れ、担当者になれる
        assign(member, staffOnly);
        assertThat(effective(member)).as("SERVE_AS_STAFF だけのグループ").containsExactly(SERVE_AS_STAFF);
        assertThat(gate.isActiveTeamStaff(member, teamId)).as("SERVE_AS_STAFF だけのグループ: 担当者").isTrue();

        // 一致するグループが複数: 権限の和集合
        assign(member, staffOnly, staffAndFiles);
        assertThat(effective(member)).as("2 グループ").containsExactlyInAnyOrder(SERVE_AS_STAFF, OTHER);
        assertThat(gate.isActiveTeamStaff(member, teamId)).as("2 グループ: 担当者").isTrue();

        // 1 つ外しても、別の有効なグループに SERVE_AS_STAFF が残れば担当者のまま
        assign(member, staffAndFiles);
        assertThat(effective(member)).as("1 つ外す").containsExactlyInAnyOrder(SERVE_AS_STAFF, OTHER);
        assertThat(gate.isActiveTeamStaff(member, teamId)).as("1 つ外す: 担当者").isTrue();

        // 最後のグループを外す: 実効権限は既定に戻り、担当者の判定は即座に偽
        assign(member);
        assertThat(gate.isActiveTeamStaff(member, teamId)).as("最後を外した直後: 担当者").isFalse();
        assertThat(gate.listActiveTeamStaffIds(teamId)).as("最後を外した直後: 候補").doesNotContain(member);
        assertThat(effective(member)).as("最後を外す").containsExactly(MEMBER_DEFAULT);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC1-8 hasPermission との違い
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC1-8: 権限なしの DEPUTY_ADMIN は hasPermission=false でも担当者。ADMIN は両方とも真")
    void deputyWithoutPermissionIsStaff() {
        Long deputy = insertUser("sasperm-deputy");
        MembershipTestHelper.insertMembership(em, deputy, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, deputy, "DEPUTY_ADMIN", teamId, null);
        em.flush();
        em.clear();

        assertThat(roleService.hasPermission(deputy, teamId, TEAM, SERVE_AS_STAFF)).isFalse();
        assertThat(gate.isActiveTeamStaff(deputy, teamId)).isTrue();
        assertThat(roleService.hasPermission(admin, teamId, TEAM, SERVE_AS_STAFF)).isTrue();
        assertThat(gate.isActiveTeamStaff(admin, teamId)).isTrue();
    }

    @Test
    @DisplayName("AC1-8: チームの MEMBER 向けグループで、在籍だけの MEMBER が hasPermission も担当者も真になる")
    void memberWithTeamGroupIsStaff() {
        Long member = insertUser("sasperm-team-group");
        MembershipTestHelper.insertMembership(em, member, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.assignPermissionGroup(em, member, teamId, null, "MEMBER", SERVE_AS_STAFF);
        em.flush();
        em.clear();

        assertThat(roleService.hasPermission(member, teamId, TEAM, SERVE_AS_STAFF)).isTrue();
        assertThat(gate.isActiveTeamStaff(member, teamId)).isTrue();
    }

    @Test
    @DisplayName("AC1-8: 組織の MEMBER 向けグループに含めると組織の hasPermission は真だが、チームの担当者にはなれない")
    void organizationGroupDoesNotMakeTeamStaff() {
        Long member = insertUser("sasperm-org-group");
        MembershipTestHelper.insertMembership(em, member, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, member, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.assignPermissionGroup(em, member, null, orgId, "MEMBER", SERVE_AS_STAFF);
        em.flush();
        em.clear();

        assertThat(roleService.hasPermission(member, orgId, "ORGANIZATION", SERVE_AS_STAFF)).isTrue();
        assertThat(gate.isActiveTeamStaff(member, teamId)).isFalse();
    }

    @Test
    @DisplayName("AC1-8: 降格後に残った DEPUTY_ADMIN 向けグループの割当だけでは、hasPermission も担当者も偽")
    void leftoverDeputyGroupDoesNotMakeStaff() {
        Long demoted = insertUser("sasperm-demoted");
        MembershipTestHelper.insertMembership(em, demoted, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.assignPermissionGroup(em, demoted, teamId, null, "DEPUTY_ADMIN", SERVE_AS_STAFF);
        em.flush();
        em.clear();

        assertThat(roleService.hasPermission(demoted, teamId, TEAM, SERVE_AS_STAFF)).isFalse();
        assertThat(gate.isActiveTeamStaff(demoted, teamId)).isFalse();
    }

    @Test
    @DisplayName("AC1-8: 複数のグループから同じ権限を得ても、候補には 1 回だけ出る")
    void duplicateGroupsListedOnce() {
        Long member = insertUser("sasperm-dup");
        MembershipTestHelper.insertMembership(em, member, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.assignPermissionGroup(em, member, teamId, null, "MEMBER", SERVE_AS_STAFF);
        MembershipTestHelper.assignPermissionGroup(em, member, teamId, null, "MEMBER", SERVE_AS_STAFF, OTHER);
        em.flush();
        em.clear();

        assertThat(gate.listActiveTeamStaffIds(teamId)).containsExactly(admin, member);
        assertThat(gate.filterActiveTeamStaff(teamId, List.of(member, member, admin)))
                .containsExactlyInAnyOrder(admin, member);
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private List<String> effective(Long userId) {
        return roleService.resolveEffectivePermissions(userId, teamId, TEAM);
    }

    private void assign(Long userId, Long... groupIds) {
        permissionGroupService.assignUserPermissionGroups(userId, teamId, TEAM,
                new UserPermissionGroupAssignRequest(List.of(groupIds)), admin);
        em.flush();
        em.clear();
    }

    private void ensurePermission(String name) {
        em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                        + "SELECT :pn, :pn, 'TEAM', NOW(), NOW() FROM DUAL "
                        + "WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = :pn)")
                .setParameter("pn", name).executeUpdate();
    }

    private void grantRoleDefault(String roleName, String permissionName) {
        RoleSeedSupport.ensureCanonical(em, roleName);
        em.createNativeQuery("INSERT INTO role_permissions (role_id, permission_id, is_default, created_at) "
                        + "SELECT r.id, p.id, 1, NOW() FROM roles r CROSS JOIN permissions p "
                        + "WHERE r.name = :rn AND p.name = :pn AND NOT EXISTS (SELECT 1 FROM role_permissions rp "
                        + "WHERE rp.role_id = r.id AND rp.permission_id = p.id)")
                .setParameter("rn", roleName).setParameter("pn", permissionName).executeUpdate();
    }

    private Long insertUser(String key) {
        String email = key + "-" + UUID.randomUUID().toString().substring(0, 6) + "@example.com";
        MembershipTestHelper.UserEmailColumns columns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:ciphertext, :lookup, 'SASPERM', 'テスト', 'SASPERM テスト', 'ACTIVE', "
                                + "1, 1, 1, 'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("ciphertext", columns.ciphertext())
                .setParameter("lookup", columns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam(String name) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
    }

    private Long insertOrganization(String name) {
        em.createNativeQuery(
                        "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                                + "supporter_enabled, version, slug, created_at, updated_at) "
                                + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                                + "CONCAT('o-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
    }
}
