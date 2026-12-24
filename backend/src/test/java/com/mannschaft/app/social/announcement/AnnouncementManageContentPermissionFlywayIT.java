package com.mannschaft.app.social.announcement;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261224-0723 お知らせの管理操作の判定が前提にする<b>本番 seed</b>を実 Flyway スキーマで固定する契約テスト。
 *
 * <p>{@code AnnouncementManageContentAuthorizationIT} は flyway 無効（ddl-auto=create）の試験 DB に本番相当の
 * 既定権限を手で入れて検査する（裁定 D4）。その「本番相当」が本当に本番の seed と一致していることを、ここで実マイグレーションに
 * 対して確かめる。手本: {@code ManageRecruitmentsPermissionFlywayIT}。</p>
 *
 * <ol>
 *   <li>権限カタログに {@code MANAGE_CONTENT} があり、ADMIN と DEPUTY_ADMIN の両方に既定（is_default=1）で付いている
 *       （V70.017）。DEPUTY_ADMIN の既定行がある以上、is_default を数える判定で絞ると全 DEPUTY が通ってしまう。</li>
 *   <li>その seed の上で、お知らせの管理資格の門 {@link ScopeContentAccessGate#hasScopeAdminOrEffectivePermission} は
 *       ADMIN と「DEPUTY_ADMIN 向けの MANAGE_CONTENT グループを持つ DEPUTY」だけを通し、権限グループの無い DEPUTY・
 *       対象ロール不一致（MEMBER 向け）のグループだけの DEPUTY を通さない（F01.2「未割当 DEPUTY は実効 0」）。チーム・組織とも。</li>
 * </ol>
 */
@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=none"
})
@ActiveProfiles("test")
@Testcontainers
@Transactional
@EnabledIf("com.mannschaft.app.social.announcement.AnnouncementManageContentPermissionFlywayIT#isDockerAvailable")
@DisplayName("CMP-261224-0723 MANAGE_CONTENT の本番 seed とお知らせ管理資格の門（Flyway 実スキーマ）")
class AnnouncementManageContentPermissionFlywayIT {

    private static final String MANAGE_CONTENT = "MANAGE_CONTENT";

    /** 検証用の架空スコープ ID（FK チェックを切って使うため実テーブル行は作らない）。 */
    private static final long TEAM_ID = 987_650_723L;
    private static final long ORG_ID = 987_660_723L;
    private static final long ADMIN_USER_ID = 907_231L;
    private static final long DEPUTY_NO_GROUP_USER_ID = 907_232L;
    private static final long DEPUTY_MC_USER_ID = 907_233L;
    private static final long DEPUTY_MEMBER_GROUP_USER_ID = 907_234L;

    @SuppressWarnings("resource")
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("mannschaft_manage_content_flyway")
            .withUsername("test")
            .withPassword("test")
            .withTmpFs(Map.of("/var/lib/mysql", "rw"))
            .withCommand("--log_bin_trust_function_creators=1");

    static {
        if (isDockerAvailable()) {
            MYSQL.start();
        }
    }

    /** Redis は外部依存のためモック化。 */
    @MockitoBean
    org.springframework.data.redis.core.StringRedisTemplate redisTemplate;

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
    }

    public static boolean isDockerAvailable() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        } catch (Exception e) {
            return false;
        }
    }

    @Autowired
    private ScopeContentAccessGate scopeContentAccessGate;

    @PersistenceContext
    private EntityManager em;

    @Test
    @DisplayName("permissions に MANAGE_CONTENT があり、ADMIN と DEPUTY_ADMIN の両方に is_default=1 で付いている（試験の seed の前提）")
    void manageContentIsSeededAsDefaultForAdminAndDeputy() {
        @SuppressWarnings("unchecked")
        List<Object> permissionRows = em.createNativeQuery("SELECT id FROM permissions WHERE name = :name")
                .setParameter("name", MANAGE_CONTENT).getResultList();
        assertThat(permissionRows).as("MANAGE_CONTENT が権限カタログに 1 行だけ登録されていること").hasSize(1);

        @SuppressWarnings("unchecked")
        List<Object[]> grants = em.createNativeQuery(
                        "SELECT r.name, rp.is_default FROM role_permissions rp "
                                + "JOIN roles r ON r.id = rp.role_id "
                                + "JOIN permissions p ON p.id = rp.permission_id "
                                + "WHERE p.name = :name ORDER BY r.name")
                .setParameter("name", MANAGE_CONTENT).getResultList();
        Map<String, Boolean> defaults = new HashMap<>();
        for (Object[] row : grants) {
            defaults.put((String) row[0], toBool(row[1]));
        }
        assertThat(defaults)
                .as("ADMIN×MANAGE_CONTENT と DEPUTY_ADMIN×MANAGE_CONTENT が is_default=1 で seed されていること（V70.017）。"
                        + "AnnouncementManageContentAuthorizationIT はこの 2 行を本番相当として手で入れる")
                .containsEntry("ADMIN", true)
                .containsEntry("DEPUTY_ADMIN", true);
    }

    @Test
    @DisplayName("本番 seed の上で、門はチーム・組織とも ADMIN と DEPUTY 向け MC グループの DEPUTY だけを通す")
    void effectiveGateHonoursGroupsOnlyForDeputy() {
        for (long userId : new long[] {ADMIN_USER_ID, DEPUTY_NO_GROUP_USER_ID, DEPUTY_MC_USER_ID,
                DEPUTY_MEMBER_GROUP_USER_ID}) {
            MembershipTestHelper.insertActiveUser(em, userId);
        }
        // FK 先（teams / organizations）は関心外のため、セッション限定で FK チェックを外す（ManageRecruitmentsPermissionFlywayIT と同じ）
        em.createNativeQuery("SET FOREIGN_KEY_CHECKS = 0").executeUpdate();
        for (String scopeType : List.of("TEAM", "ORGANIZATION")) {
            Long teamId = "TEAM".equals(scopeType) ? TEAM_ID : null;
            Long orgId = "TEAM".equals(scopeType) ? null : ORG_ID;
            assignRole(ADMIN_USER_ID, "ADMIN", teamId, orgId);
            assignRole(DEPUTY_NO_GROUP_USER_ID, "DEPUTY_ADMIN", teamId, orgId);
            assignRole(DEPUTY_MC_USER_ID, "DEPUTY_ADMIN", teamId, orgId);
            assignRole(DEPUTY_MEMBER_GROUP_USER_ID, "DEPUTY_ADMIN", teamId, orgId);
            MembershipTestHelper.assignPermissionGroup(em, DEPUTY_MC_USER_ID, teamId, orgId, "DEPUTY_ADMIN",
                    MANAGE_CONTENT);
            MembershipTestHelper.assignPermissionGroup(em, DEPUTY_MEMBER_GROUP_USER_ID, teamId, orgId, "MEMBER",
                    MANAGE_CONTENT);
        }
        em.flush();
        em.clear();

        for (String scopeType : List.of("TEAM", "ORGANIZATION")) {
            long scopeId = "TEAM".equals(scopeType) ? TEAM_ID : ORG_ID;
            assertThat(scopeContentAccessGate.hasScopeAdminOrEffectivePermission(
                    ADMIN_USER_ID, scopeId, scopeType, MANAGE_CONTENT)).as("%s ADMIN", scopeType).isTrue();
            assertThat(scopeContentAccessGate.hasScopeAdminOrEffectivePermission(
                    DEPUTY_MC_USER_ID, scopeId, scopeType, MANAGE_CONTENT))
                    .as("%s DEPUTY_ADMIN 向け MANAGE_CONTENT グループの DEPUTY", scopeType).isTrue();
            assertThat(scopeContentAccessGate.hasScopeAdminOrEffectivePermission(
                    DEPUTY_NO_GROUP_USER_ID, scopeId, scopeType, MANAGE_CONTENT))
                    .as("%s 権限グループの無い DEPUTY（既定行 is_default=1 があっても実効 0）", scopeType).isFalse();
            assertThat(scopeContentAccessGate.hasScopeAdminOrEffectivePermission(
                    DEPUTY_MEMBER_GROUP_USER_ID, scopeId, scopeType, MANAGE_CONTENT))
                    .as("%s MEMBER 向けグループだけの DEPUTY（対象ロール不一致）", scopeType).isFalse();
        }
    }

    private void assignRole(long userId, String roleName, Long teamId, Long orgId) {
        em.createNativeQuery(
                        "INSERT INTO user_roles (user_id, role_id, team_id, organization_id, created_at, updated_at) "
                                + "SELECT :userId, r.id, :teamId, :orgId, NOW(), NOW() FROM roles r WHERE r.name = :roleName")
                .setParameter("userId", userId)
                .setParameter("teamId", teamId)
                .setParameter("orgId", orgId)
                .setParameter("roleName", roleName)
                .executeUpdate();
    }

    private static boolean toBool(Object v) {
        if (v instanceof Boolean b) {
            return b;
        }
        if (v instanceof Number n) {
            return n.intValue() != 0;
        }
        throw new IllegalStateException("想定外の型: " + (v == null ? "null" : v.getClass()));
    }
}
