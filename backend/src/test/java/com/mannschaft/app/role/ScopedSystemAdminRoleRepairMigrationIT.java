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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * スコープ付き SYSTEM_ADMIN の user_roles 行を是正する migration（{@value #MIGRATION_PATTERN}）の試練
 * （CMP-261212-2146）。
 *
 * <p>ロール変更 API が変更先ロールを許可リストで絞っていなかったため、team_id / organization_id が非 NULL の
 * SYSTEM_ADMIN 行（スコープ付き SYSTEM_ADMIN）ができえた。有効ロールの算出（{@code resolveEffectiveRole}）は
 * user_roles の名前と priority をそのまま採るので、そのスコープで最強（priority 1）になる。是正は:</p>
 * <ul>
 *   <li>同じスコープに在籍中の MEMBER の在籍がある行 → 暫定の MEMBER 行に置き換える（ロール変更で MEMBER に
 *       戻したときと同じ形。除名・ロール変更が行を前提にするため行は残す）</li>
 *   <li>それ以外（在籍なし・退出済み・SUPPORTER の在籍）→ 行を消す</li>
 *   <li>対象の利用者の当該スコープの権限グループ割当のうち、新しい有効ロールに合わないもの（MEMBER 行にした人は
 *       target_role が MEMBER 以外、消した人はすべて）を外す（{@code RolePermissionCleanupService#removeMismatched} と同じ）</li>
 *   <li>是正したスコープの認可キャッシュ世代を進める</li>
 * </ul>
 * <p>プラットフォームの SYSTEM_ADMIN（スコープなし）・通常の ADMIN 行・関係ないスコープは変えない。2 回流しても同じ。</p>
 *
 * <p>実際の migration ファイルを classpath から読み、テストの取引の中の接続へ流す（テスト環境の表は Hibernate が作る。
 * 一時表を使わない SQL なので暗黙のコミットは起きず、終了時に巻き戻る）。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("スコープ付き SYSTEM_ADMIN の是正 migration")
class ScopedSystemAdminRoleRepairMigrationIT extends AbstractMySqlIntegrationTest {

    static final String MIGRATION_PATTERN = "classpath:db/migration/V*__fix_scoped_system_admin_user_roles.sql";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private AccessControlService accessControlService;
    @PersistenceContext private EntityManager em;

    private Long teamId;
    private Long otherTeamId;
    private Long orgId;

    @BeforeEach
    void setUp() {
        teamId = insertScope("teams", "SSA チーム");
        otherTeamId = insertScope("teams", "SSA 他チーム");
        orgId = insertScope("organizations", "SSA 組織");
        for (String name : List.of("SYSTEM_ADMIN", "ADMIN", "DEPUTY_ADMIN", "MEMBER", "SUPPORTER", "GUEST")) {
            RoleSeedSupport.ensureCanonical(em, name);
        }
        em.flush();
    }

    @Test
    @DisplayName("MEMBER 在籍ありは MEMBER 行に、それ以外は行を消す。権限グループと世代も是正し、非対象は不変。2 回流しても同じ")
    void repairsScopedSystemAdminRowsIdempotently() throws Exception {
        Long deputyGroup = insertGroup(teamId, null, "DEPUTY_ADMIN");
        Long memberGroup = insertGroup(teamId, null, "MEMBER");

        // 対象: チームのスコープ付き SYSTEM_ADMIN ＋ MEMBER 在籍（ロール変更で作られた形）→ MEMBER 行
        Long teamMemberSa = insertUser("ssa-t-member@example.com");
        MembershipTestHelper.insertMembership(em, teamMemberSa, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        insertRoleRow(teamMemberSa, "SYSTEM_ADMIN", teamId, null);
        assignGroup(teamMemberSa, deputyGroup);
        assignGroup(teamMemberSa, memberGroup);

        // 対象: 組織のスコープ付き SYSTEM_ADMIN ＋ MEMBER 在籍 → MEMBER 行
        Long orgMemberSa = insertUser("ssa-o-member@example.com");
        MembershipTestHelper.insertMembership(em, orgMemberSa, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        insertRoleRow(orgMemberSa, "SYSTEM_ADMIN", null, orgId);

        // 対象: SUPPORTER 在籍だけ → 行を消す（SUPPORTER は user_roles に行を持たない）
        Long supporterSa = insertUser("ssa-t-supporter@example.com");
        MembershipTestHelper.insertMembership(em, supporterSa, ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
        insertRoleRow(supporterSa, "SYSTEM_ADMIN", teamId, null);
        assignGroup(supporterSa, memberGroup);

        // 対象: 在籍は退出済み → 行を消す
        Long leftSa = insertUser("ssa-t-left@example.com");
        MembershipTestHelper.insertMembership(em, leftSa, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        em.createNativeQuery("UPDATE memberships SET left_at = NOW(), leave_reason = 'SELF' WHERE user_id = :u")
                .setParameter("u", leftSa).executeUpdate();
        insertRoleRow(leftSa, "SYSTEM_ADMIN", teamId, null);

        // 非対象: プラットフォームの SYSTEM_ADMIN（スコープなし）
        Long platformSa = insertUser("ssa-platform@example.com");
        insertRoleRow(platformSa, "SYSTEM_ADMIN", null, null);

        // 非対象: 同じチームの通常の ADMIN（権限グループも触らない）
        Long admin = insertUser("ssa-t-admin@example.com");
        MembershipTestHelper.insertMembership(em, admin, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        insertRoleRow(admin, "ADMIN", teamId, null);
        Long deputy = insertUser("ssa-t-deputy@example.com");
        MembershipTestHelper.insertMembership(em, deputy, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        insertRoleRow(deputy, "DEPUTY_ADMIN", teamId, null);
        assignGroup(deputy, deputyGroup);

        // 世代: 是正するチームは既存行あり（5）、組織は行なし、関係ないチームは既存行あり（7）
        setGeneration("TEAM", teamId, 5);
        setGeneration("TEAM", otherTeamId, 7);
        em.flush();
        em.clear();

        assertThat(accessControlService.hasRoleOrAbove(teamMemberSa, teamId, "TEAM", "ADMIN"))
                .as("是正前はスコープ付き SYSTEM_ADMIN がそのスコープで ADMIN 以上になる（再現）").isTrue();

        runMigration();

        assertThat(roleNames(teamMemberSa, "team_id", teamId)).containsExactly("MEMBER");
        assertThat(roleNames(orgMemberSa, "organization_id", orgId)).containsExactly("MEMBER");
        assertThat(roleNames(supporterSa, "team_id", teamId)).isEmpty();
        assertThat(roleNames(leftSa, "team_id", teamId)).isEmpty();
        assertThat(platformRoleNames(platformSa)).containsExactly("SYSTEM_ADMIN");
        assertThat(roleNames(admin, "team_id", teamId)).containsExactly("ADMIN");
        assertThat(roleNames(deputy, "team_id", teamId)).containsExactly("DEPUTY_ADMIN");

        assertThat(groupsOf(teamMemberSa)).containsExactly(memberGroup);
        assertThat(groupsOf(supporterSa)).isEmpty();
        assertThat(groupsOf(deputy)).containsExactly(deputyGroup);

        assertThat(generation("TEAM", teamId)).isEqualTo(6L);
        assertThat(generation("ORGANIZATION", orgId)).isEqualTo(1L);
        assertThat(generation("TEAM", otherTeamId)).isEqualTo(7L);

        assertThat(accessControlService.resolveEffectiveRoleName(teamMemberSa, teamId, "TEAM")).isEqualTo("MEMBER");
        assertThat(accessControlService.hasRoleOrAbove(teamMemberSa, teamId, "TEAM", "ADMIN")).isFalse();
        assertThat(accessControlService.resolveEffectiveRoleName(orgMemberSa, orgId, "ORGANIZATION"))
                .isEqualTo("MEMBER");
        assertThat(accessControlService.resolveEffectiveRoleName(supporterSa, teamId, "TEAM")).isEqualTo("SUPPORTER");
        assertThat(accessControlService.resolveEffectiveRoleName(leftSa, teamId, "TEAM")).isNull();
        assertThat(scopedSystemAdminRows()).isZero();

        // 冪等: 2 回目は何も変えない（世代も進めない）
        String afterFirst = state(List.of(teamMemberSa, orgMemberSa, supporterSa, leftSa, platformSa, admin, deputy));
        runMigration();
        assertThat(state(List.of(teamMemberSa, orgMemberSa, supporterSa, leftSa, platformSa, admin, deputy)))
                .isEqualTo(afterFirst);
    }

    // ---------------------------------------------------------------- helpers

    private void runMigration() throws Exception {
        Resource[] found = new PathMatchingResourcePatternResolver().getResources(MIGRATION_PATTERN);
        assertThat(found).as("是正 migration %s が 1 本だけあること", MIGRATION_PATTERN).hasSize(1);
        em.flush();
        em.clear();
        jdbc.execute((ConnectionCallback<Void>) connection -> {
            ScriptUtils.executeSqlScript(connection, found[0]);
            return null;
        });
        em.clear();
    }

    private String state(List<Long> users) {
        StringBuilder sb = new StringBuilder();
        for (Long u : users) {
            sb.append(jdbc.queryForList("SELECT ur.id, r.name, ur.team_id, ur.organization_id FROM user_roles ur "
                    + "JOIN roles r ON r.id = ur.role_id WHERE ur.user_id = ? ORDER BY ur.id", u)).append('|');
            sb.append(jdbc.queryForList("SELECT group_id FROM user_permission_groups WHERE user_id = ? ORDER BY id", u))
                    .append('|');
        }
        sb.append(jdbc.queryForList("SELECT scope_type, scope_id, generation FROM role_permission_cache_generations "
                + "WHERE (scope_type = 'TEAM' AND scope_id IN (?, ?)) OR (scope_type = 'ORGANIZATION' AND scope_id = ?) "
                + "ORDER BY scope_type, scope_id", teamId, otherTeamId, orgId));
        return sb.toString();
    }

    private List<String> roleNames(Long userId, String column, Long scopeId) {
        return jdbc.queryForList("SELECT r.name FROM user_roles ur JOIN roles r ON r.id = ur.role_id "
                + "WHERE ur.user_id = ? AND ur." + column + " = ?", String.class, userId, scopeId);
    }

    private List<String> platformRoleNames(Long userId) {
        return jdbc.queryForList("SELECT r.name FROM user_roles ur JOIN roles r ON r.id = ur.role_id "
                + "WHERE ur.user_id = ? AND ur.team_id IS NULL AND ur.organization_id IS NULL", String.class, userId);
    }

    private List<Long> groupsOf(Long userId) {
        return jdbc.queryForList("SELECT group_id FROM user_permission_groups WHERE user_id = ? ORDER BY group_id",
                Long.class, userId);
    }

    private long scopedSystemAdminRows() {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM user_roles ur JOIN roles r ON r.id = ur.role_id "
                + "WHERE r.name = 'SYSTEM_ADMIN' AND (ur.team_id IN (?, ?) OR ur.organization_id = ?)",
                Long.class, teamId, otherTeamId, orgId);
        return n == null ? 0 : n;
    }

    private Long generation(String scopeType, Long scopeId) {
        List<Long> rows = jdbc.queryForList("SELECT generation FROM role_permission_cache_generations "
                + "WHERE scope_type = ? AND scope_id = ?", Long.class, scopeType, scopeId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private void setGeneration(String scopeType, Long scopeId, long generation) {
        em.createNativeQuery("INSERT INTO role_permission_cache_generations (id, scope_type, scope_id, generation, "
                        + "updated_at) VALUES (UUID_TO_BIN(UUID()), :t, :s, :g, UTC_TIMESTAMP(3)) "
                        + "ON DUPLICATE KEY UPDATE generation = :g")
                .setParameter("t", scopeType).setParameter("s", scopeId).setParameter("g", generation)
                .executeUpdate();
    }

    private Long insertGroup(Long team, Long org, String targetRole) {
        em.createNativeQuery("INSERT INTO permission_groups (team_id, organization_id, target_role, name, created_at, "
                        + "updated_at) VALUES (:t, :o, :r, :n, NOW(), NOW())")
                .setParameter("t", team).setParameter("o", org).setParameter("r", targetRole)
                .setParameter("n", "SSA " + targetRole).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult()).longValue();
    }

    private void assignGroup(Long userId, Long groupId) {
        em.createNativeQuery("INSERT INTO user_permission_groups (user_id, group_id, created_at) "
                        + "VALUES (:u, :g, NOW())")
                .setParameter("u", userId).setParameter("g", groupId).executeUpdate();
    }

    /** user_roles へ直接 1 行置く（是正前の壊れたデータを作るため、テスト補助の検査を通さない）。 */
    private void insertRoleRow(Long userId, String roleName, Long team, Long org) {
        em.createNativeQuery("INSERT INTO user_roles (user_id, role_id, team_id, organization_id, created_at, "
                        + "updated_at) SELECT :u, id, :t, :o, NOW(), NOW() FROM roles WHERE name = :n")
                .setParameter("u", userId).setParameter("t", team).setParameter("o", org).setParameter("n", roleName)
                .executeUpdate();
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
                                + "VALUES (:ciphertext, :lookup, 'SSA', 'テスト', 'SSA テスト', 'ACTIVE', "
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

    private Long insertScope(String table, String name) {
        String sql = "teams".equals(table)
                ? "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                + "created_at, updated_at) VALUES (:name, 'PUBLIC', 1, 0, 0, "
                + "CONCAT('ssa-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())"
                : "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                + "supporter_enabled, version, slug, created_at, updated_at) "
                + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                + "CONCAT('ssa-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())";
        em.createNativeQuery(sql).setParameter("name", name).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM " + table + " WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
    }
}
