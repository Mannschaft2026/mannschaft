package com.mannschaft.app.role.migration;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MySQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261211-1354 AC7（試練・実装前 red）: ADMIN 以外が作成した権限グループ・ADMIN 以外による割当を消す Flyway を、
 * 実 MySQL の歴史スキーマで固定する。
 *
 * <p>是正前は DEPUTY_ADMIN が権限グループを作成・割当できた（自己付与の穴）。マスター裁定（2026-12-12）により、
 * 作成者（{@code permission_groups.created_by}）がそのスコープの ADMIN でないグループと、その権限・割当、
 * および割当者（{@code user_permission_groups.assigned_by}）がグループのスコープの ADMIN でない割当を消す。
 * 開発用 DB しかなく本番は未構築のため、削除してよい（マスター裁定 4）。</p>
 * <ul>
 *   <li>作成者がスコープの ADMIN のグループは残す（論理削除済みでも残す）</li>
 *   <li>作成者が DEPUTY_ADMIN・他スコープの ADMIN のグループは、論理削除済みを含めて物理削除し、権限行・割当も消す</li>
 *   <li>作成者が NULL のグループは残す（グループ自体は権限を与えない。権限を与える割当は割当者で判定して消す）</li>
 *   <li>割当者がグループのスコープの ADMIN でない割当（DEPUTY_ADMIN・他スコープの ADMIN・NULL）は消す</li>
 *   <li>アーカイブ退避の割当（{@code archived_membership_grants} の PERMISSION_GROUP）も、消したグループを指すもの・
 *       付与者が ADMIN でないものは消す（復元で穴が戻らないように）。ROLE の退避は触らない</li>
 *   <li>削除で権限が変わるスコープ（消したグループ・消した割当のグループのスコープ）の認可キャッシュ世代
 *       （{@code role_permission_cache_generations}）を進める。行が無ければ世代 1 で作る。影響の無いスコープは触らない</li>
 *   <li>再実行しても何も実行されない（冪等）</li>
 * </ul>
 */
@EnabledIf("com.mannschaft.app.role.migration.FlywayNonAdminPermissionGroupCleanupMigrationTest#isDockerAvailable")
@DisplayName("CMP-261211-1354 AC7: ADMIN 以外が作成・割当した権限グループの削除 migration")
class FlywayNonAdminPermissionGroupCleanupMigrationTest {

    /**
     * 本 CMP の削除 migration（V309）の直前の最新 migration（main の V308）。削除 migration は main の最大 major + 1 で採番する
     * （backend/.claudecode.md §18）。この版まで当ててからデータを入れ、最新まで当てて削除を確かめる。
     */
    private static final String BEFORE_CLEANUP = "308.20261222222144";

    private static final long TEAM = 990_001L;
    private static final long OTHER_TEAM = 990_002L;
    private static final long ORG = 990_101L;

    private static final long ADMIN = 991_001L;
    private static final long DEPUTY = 991_002L;
    private static final long OTHER_TEAM_ADMIN = 991_003L;
    private static final long ORG_ADMIN = 991_004L;
    private static final long ORG_DEPUTY = 991_005L;
    private static final long TARGET = 991_006L;

    @SuppressWarnings("resource")
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("pg_cleanup").withUsername("test").withPassword("test")
            .withTmpFs(Map.of("/var/lib/mysql", "rw"))
            .withCommand("--log_bin_trust_function_creators=1");

    static boolean isDockerAvailable() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        } catch (Exception e) {
            return false;
        }
    }

    @BeforeAll
    static void start() {
        MYSQL.start();
    }

    @AfterAll
    static void stop() {
        MYSQL.stop();
    }

    @Test
    @DisplayName("ADMIN 以外が作成したグループと ADMIN 以外による割当だけが消え、ADMIN 作成・ADMIN 割当は残る（冪等）")
    void ADMIN以外の作成と割当だけを消す() throws Exception {
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion(BEFORE_CLEANUP)).load().migrate();
        try (Connection connection = DriverManager.getConnection(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
             Statement s = connection.createStatement()) {
            s.execute("SET FOREIGN_KEY_CHECKS = 0");
            s.executeUpdate("INSERT INTO user_roles (user_id, role_id, team_id, organization_id, created_at, updated_at) "
                    + "SELECT u.uid, r.id, u.tid, u.oid, NOW(), NOW() FROM roles r JOIN ("
                    + "  SELECT " + ADMIN + " uid, 'ADMIN' rn, " + TEAM + " tid, NULL oid"
                    + "  UNION ALL SELECT " + DEPUTY + ", 'DEPUTY_ADMIN', " + TEAM + ", NULL"
                    + "  UNION ALL SELECT " + OTHER_TEAM_ADMIN + ", 'ADMIN', " + OTHER_TEAM + ", NULL"
                    + "  UNION ALL SELECT " + ORG_ADMIN + ", 'ADMIN', NULL, " + ORG
                    + "  UNION ALL SELECT " + ORG_DEPUTY + ", 'DEPUTY_ADMIN', NULL, " + ORG
                    + "  UNION ALL SELECT " + TARGET + ", 'DEPUTY_ADMIN', " + TEAM + ", NULL"
                    + ") u ON u.rn = r.name");
            // g1: ADMIN 作成（残す） / g2: DEPUTY 作成（消す） / g3: 他チームの ADMIN 作成（消す）
            // g4: 作成者 NULL（残す） / g5: DEPUTY 作成・論理削除済み（消す） / g6: 組織 ADMIN 作成（残す）
            // g7: 組織 DEPUTY 作成（消す） / g8: ADMIN 作成・論理削除済み（残す）
            s.executeUpdate("INSERT INTO permission_groups (id, team_id, organization_id, target_role, name, created_by, "
                    + "deleted_at, created_at, updated_at) VALUES "
                    + "(992001, " + TEAM + ", NULL, 'DEPUTY_ADMIN', 'g1', " + ADMIN + ", NULL, NOW(), NOW()),"
                    + "(992002, " + TEAM + ", NULL, 'DEPUTY_ADMIN', 'g2', " + DEPUTY + ", NULL, NOW(), NOW()),"
                    + "(992003, " + TEAM + ", NULL, 'DEPUTY_ADMIN', 'g3', " + OTHER_TEAM_ADMIN + ", NULL, NOW(), NOW()),"
                    + "(992004, " + TEAM + ", NULL, 'MEMBER', 'g4', NULL, NULL, NOW(), NOW()),"
                    + "(992005, " + TEAM + ", NULL, 'DEPUTY_ADMIN', 'g5', " + DEPUTY + ", NOW(), NOW(), NOW()),"
                    + "(992006, NULL, " + ORG + ", 'DEPUTY_ADMIN', 'g6', " + ORG_ADMIN + ", NULL, NOW(), NOW()),"
                    + "(992007, NULL, " + ORG + ", 'DEPUTY_ADMIN', 'g7', " + ORG_DEPUTY + ", NULL, NOW(), NOW()),"
                    + "(992008, " + TEAM + ", NULL, 'DEPUTY_ADMIN', 'g8', " + ADMIN + ", NOW(), NOW(), NOW())");
            long permissionId = scalar(s, "SELECT MIN(id) FROM permissions");
            s.executeUpdate("INSERT INTO permission_group_permissions (group_id, permission_id, created_at) "
                    + "SELECT g.id, " + permissionId + ", NOW() FROM permission_groups g WHERE g.id BETWEEN 992001 AND 992008");
            // 割当: (id, group, assigned_by)
            s.executeUpdate("INSERT INTO user_permission_groups (id, user_id, group_id, assigned_by, created_at) VALUES "
                    + "(993001, " + TARGET + ", 992001, " + ADMIN + ", NOW()),"          // 残す
                    + "(993002, " + DEPUTY + ", 992001, " + DEPUTY + ", NOW()),"         // 自己割当: 消す
                    + "(993003, " + ORG_DEPUTY + ", 992001, NULL, NOW()),"               // 割当者 NULL: 消す
                    + "(993004, " + OTHER_TEAM_ADMIN + ", 992001, " + ORG_ADMIN + ", NOW()),"  // 他スコープの ADMIN: 消す
                    + "(993005, " + TARGET + ", 992002, " + ADMIN + ", NOW()),"          // グループごと消す
                    + "(993006, " + TARGET + ", 992004, " + ADMIN + ", NOW()),"          // 作成者 NULL のグループへの ADMIN 割当: 残す
                    + "(993007, " + ORG_DEPUTY + ", 992006, " + ORG_ADMIN + ", NOW()),"  // 残す
                    + "(993008, " + ORG_DEPUTY + ", 992006, " + ORG_DEPUTY + ", NOW()),"  // 消す
                    + "(993009, " + ORG_DEPUTY + ", 992007, " + ORG_ADMIN + ", NOW())");  // グループごと消す
            // アーカイブ退避: (grant_type, ref, granted_by)
            s.executeUpdate("INSERT INTO archived_membership_grants (id, membership_id, archive_generation, grant_type, "
                    + "grant_ref_id, granted_by, revoked_at, restored_at, created_at, updated_at) VALUES "
                    + "(UNHEX('01000000000000000000000000000001'), 1, 1, 'PERMISSION_GROUP', 992001, " + ADMIN
                    + ", NOW(3), NULL, NOW(3), NOW(3)),"   // 残す
                    + "(UNHEX('01000000000000000000000000000002'), 1, 1, 'PERMISSION_GROUP', 992001, " + DEPUTY
                    + ", NOW(3), NULL, NOW(3), NOW(3)),"   // 消す
                    + "(UNHEX('01000000000000000000000000000003'), 1, 1, 'PERMISSION_GROUP', 992002, " + ADMIN
                    + ", NOW(3), NULL, NOW(3), NOW(3)),"   // 消す（グループが消える）
                    + "(UNHEX('01000000000000000000000000000004'), 1, 1, 'ROLE', 3, " + DEPUTY
                    + ", NOW(3), NULL, NOW(3), NOW(3))");  // 残す（ROLE は対象外）
            // 認可キャッシュ世代: TEAM は既存行（5）、OTHER_TEAM は影響なしの既存行（7）、ORG は行なし
            s.executeUpdate("INSERT INTO role_permission_cache_generations (id, scope_type, scope_id, generation, updated_at) "
                    + "VALUES (UNHEX('02000000000000000000000000000001'), 'TEAM', " + TEAM + ", 5, NOW(3)),"
                    + "(UNHEX('02000000000000000000000000000002'), 'TEAM', " + OTHER_TEAM + ", 7, NOW(3))");
            s.execute("SET FOREIGN_KEY_CHECKS = 1");
        }

        Flyway latest = Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration").load();
        assertThat(latest.migrate().success).isTrue();

        try (Connection connection = DriverManager.getConnection(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
             Statement s = connection.createStatement()) {
            assertThat(ids(s, "SELECT id FROM permission_groups WHERE id BETWEEN 992001 AND 992008 ORDER BY id"))
                    .containsExactly(992001L, 992004L, 992006L, 992008L);
            assertThat(ids(s, "SELECT group_id FROM permission_group_permissions "
                    + "WHERE group_id BETWEEN 992001 AND 992008 ORDER BY group_id"))
                    .containsExactly(992001L, 992004L, 992006L, 992008L);
            assertThat(ids(s, "SELECT id FROM user_permission_groups WHERE id BETWEEN 993001 AND 993009 ORDER BY id"))
                    .containsExactly(993001L, 993006L, 993007L);
            assertThat(ids(s, "SELECT CONV(HEX(SUBSTRING(id, 16, 1)), 16, 10) FROM archived_membership_grants "
                    + "WHERE membership_id = 1 ORDER BY id"))
                    .containsExactly(1L, 4L);
            // 権限が変わったスコープの世代だけを進める（TEAM 5→6、ORG は行を作って 1、OTHER_TEAM は 7 のまま）
            assertThat(scalar(s, "SELECT generation FROM role_permission_cache_generations "
                    + "WHERE scope_type = 'TEAM' AND scope_id = " + TEAM)).isEqualTo(6L);
            assertThat(scalar(s, "SELECT generation FROM role_permission_cache_generations "
                    + "WHERE scope_type = 'ORGANIZATION' AND scope_id = " + ORG)).isEqualTo(1L);
            assertThat(scalar(s, "SELECT generation FROM role_permission_cache_generations "
                    + "WHERE scope_type = 'TEAM' AND scope_id = " + OTHER_TEAM)).isEqualTo(7L);
        }

        // 冪等: 再実行しても実行される migration は無い
        assertThat(latest.migrate().migrationsExecuted).isZero();
    }

    private static long scalar(Statement s, String sql) throws Exception {
        try (ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static List<Long> ids(Statement s, String sql) throws Exception {
        List<Long> result = new ArrayList<>();
        try (ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) {
                result.add(rs.getLong(1));
            }
        }
        return result;
    }
}
