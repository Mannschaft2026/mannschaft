package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.common.featuregate.ExtendedScopeViewTargets.Target;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;

/**
 * 表示版ヘッダ（陣 A4-7 T0・S0）の実 HTTP 統合試験。
 *
 * <ul>
 *   <li>一覧（{@link ExtendedScopeViewTargets}）の対象 API にだけ {@code X-Extended-Scope-View} が付く。対象外には付かない。</li>
 *   <li>例外の応答（404・403 等）にも残る。Security で終わる 401 には付かない。</li>
 *   <li>対象の GET は {@code Cache-Control: no-store}。</li>
 *   <li>CORS: 応答ヘッダを公開し、要求ヘッダを許可する。</li>
 *   <li>一覧の全項目が実在する Controller のマッピングと一致する（パスの書き間違いを検出）。</li>
 * </ul>
 * <p>実 API での 400・403・409 は扱わない（業務 Service が照合を呼ぶ T2・T3a・T4 の試験が扱う）。</p>
 */
@DisplayName("表示版ヘッダの実 HTTP 統合試験（A4-7 T0 / S0）")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ExtendedScopeViewIT extends AbstractMySqlIntegrationTest {

    private static final String HEADER = "X-Extended-Scope-View";
    private static final String ORIGIN = "http://localhost:3000";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;

    private static final long ADMIN_ID = 926_120_701L;
    private static final String SLUG_PREFIX = "a47t0-";
    private static Long teamId;
    private static String teamSlug;

    /** 本クラスが種まきする前の状態。ceilingDefault が null なら MEMBER の role_permissions 行は無かった。 */
    private record SeedBefore(boolean permissionExisted, Boolean ceilingDefault) {
    }

    /** 権限名ごとの種まき前の状態。共有 DB を後続クラスへ元どおり返すために使う。 */
    private static final Map<String, SeedBefore> SEEDED = new LinkedHashMap<>();

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @PersistenceContext
    private EntityManager em;

    private static RequestPostProcessor loginUser() {
        return user(Long.toString(ADMIN_ID)).roles("USER");
    }

    /** 有効なチームとその ADMIN（正常系で 200 を確かめるため）。 */
    @BeforeEach
    void ensureFixture() {
        if (teamId != null && jdbc.queryForObject("SELECT COUNT(*) FROM teams WHERE id = ?", Integer.class, teamId) > 0) {
            return;
        }
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            teamSlug = SLUG_PREFIX + java.util.UUID.randomUUID().toString().substring(0, 8);
            teamId = TeamOrgFixtureHelper.insertTeam(em, "A4-7 T0 チーム", teamSlug);
            MembershipTestHelper.insertActiveUser(em, ADMIN_ID);
            MembershipTestHelper.insertMembership(em, ADMIN_ID, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, ADMIN_ID, "ADMIN", teamId, null);
            seedMemberDefaultPermissions();
        });
    }

    /** /admin/member-permissions が 200 になるよう、MEMBER ロールと既定 3 権限の天井を用意する（test profile は Flyway 無効）。 */
    private void seedMemberDefaultPermissions() {
        RoleSeedSupport.ensureCanonical(em, "MEMBER");
        RoleSeedSupport.ensureCanonical(em, "SUPPORTER");
        long memberRoleId = ((Number) em.createNativeQuery("SELECT id FROM roles WHERE name = 'MEMBER'")
                .getSingleResult()).longValue();
        for (String name : java.util.List.of("MANAGE_SCHEDULES", "MANAGE_FILES", "MANAGE_POSTS")) {
            boolean permissionExisted = !em.createNativeQuery("SELECT id FROM permissions WHERE name = :n")
                    .setParameter("n", name).getResultList().isEmpty();
            if (!permissionExisted) {
                em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                        + "VALUES (:n, :n, 'TEAM', NOW(6), NOW(6))")
                        .setParameter("n", name).executeUpdate();
            }
            long pid = ((Number) em.createNativeQuery("SELECT id FROM permissions WHERE name = :n")
                    .setParameter("n", name).getSingleResult()).longValue();
            java.util.List<?> before = em.createNativeQuery("SELECT CAST(is_default AS SIGNED) FROM role_permissions "
                            + "WHERE role_id = :r AND permission_id = :p")
                    .setParameter("r", memberRoleId).setParameter("p", pid).getResultList();
            Boolean ceilingDefault = before.isEmpty() ? null : ((Number) before.get(0)).intValue() == 1;
            // 作り直しで再実行されても、最初に見た（本クラスが触る前の）状態を保つ。
            SEEDED.putIfAbsent(name, new SeedBefore(permissionExisted, ceilingDefault));
            if (ceilingDefault == null) {
                em.createNativeQuery("INSERT INTO role_permissions (role_id, permission_id, is_default, created_at) "
                        + "VALUES (:r, :p, 1, NOW(6))")
                        .setParameter("r", memberRoleId).setParameter("p", pid).executeUpdate();
            } else {
                em.createNativeQuery("UPDATE role_permissions SET is_default = 1 "
                        + "WHERE role_id = :r AND permission_id = :p")
                        .setParameter("r", memberRoleId).setParameter("p", pid).executeUpdate();
            }
        }
    }

    /**
     * MEMBER の天井と権限を種まき前へ戻す。残すと同じ JVM・同じ DB の後続クラスで
     * 「権限の無い部員」が権限ありになる。roles は他テストも前提にする共通シードなので戻さない。
     */
    private static void restoreMemberDefaultPermissions(JdbcTemplate jdbc) {
        SEEDED.forEach((name, before) -> {
            if (before.ceilingDefault() == null) {
                jdbc.update("DELETE rp FROM role_permissions rp JOIN roles r ON r.id = rp.role_id "
                        + "JOIN permissions p ON p.id = rp.permission_id "
                        + "WHERE r.name = 'MEMBER' AND p.name = ?", name);
            } else {
                jdbc.update("UPDATE role_permissions rp JOIN roles r ON r.id = rp.role_id "
                        + "JOIN permissions p ON p.id = rp.permission_id SET rp.is_default = ? "
                        + "WHERE r.name = 'MEMBER' AND p.name = ?", before.ceilingDefault(), name);
            }
            if (!before.permissionExisted()) {
                jdbc.update("DELETE FROM permissions WHERE name = ?", name);
            }
        });
        SEEDED.clear();
    }

    @AfterAll
    static void cleanupFixture(@Autowired JdbcTemplate jdbc) {
        restoreMemberDefaultPermissions(jdbc);
        jdbc.update("DELETE FROM user_roles WHERE user_id = ?", ADMIN_ID);
        jdbc.update("DELETE FROM memberships WHERE user_id = ?", ADMIN_ID);
        jdbc.update("DELETE FROM users WHERE id = ?", ADMIN_ID);
        jdbc.update("DELETE FROM teams WHERE slug LIKE '" + SLUG_PREFIX + "%'");
        teamId = null;
    }

    /** 有効なスコープと ADMIN で呼べる対象の GET（200 になる正常系）。 */
    private static String[] successfulGets() {
        return new String[]{
                "/api/v1/permissions?scopeType=TEAM&scopeId=" + teamId,
                "/api/v1/notification-type-preferences",
                "/api/v1/admin/permission-groups?scopeType=TEAM&scopeId=" + teamId,
                "/api/v1/admin/member-permissions?scopeType=TEAM&scopeId=" + teamId,
                "/api/v1/teams/" + teamSlug + "/permission-groups",
                "/api/v1/teams/" + teamSlug + "/modules",
                "/api/v1/teams/" + teamSlug + "/modules/catalog",
                "/api/v1/teams/" + teamSlug + "/feature-display-policies"};
    }

    private void assertSuccessWithHeader(String expectedView) throws Exception {
        for (String path : successfulGets()) {
            MvcResult result = mockMvc.perform(get(path).with(loginUser())).andReturn();
            assertThat(result.getResponse().getStatus()).as("200 になる正常系: %s 本文=%s", path,
                    result.getResponse().getContentAsString()).isEqualTo(200);
            assertThat(result.getResponse().getHeader(HEADER)).as(path).isEqualTo(expectedView);
            assertThat(result.getResponse().getHeader(HttpHeaders.CACHE_CONTROL)).as(path).contains("no-store");
        }
    }

    @Test
    @DisplayName("一覧の全項目が、実在する Controller のメソッドとパスに一致する（書き間違い・改名の検出）")
    void 一覧は実在のマッピングと一致する() {
        Set<String> actual = new HashSet<>();
        for (RequestMappingInfo info : handlerMapping.getHandlerMethods().keySet()) {
            if (info.getPathPatternsCondition() == null) {
                continue;
            }
            for (String pattern : info.getPathPatternsCondition().getPatternValues()) {
                for (RequestMethod method : info.getMethodsCondition().getMethods()) {
                    actual.add(method.name() + " " + ExtendedScopeViewTargets.normalize(pattern));
                }
            }
        }
        for (Target target : ExtendedScopeViewTargets.all()) {
            assertThat(actual).as("対象一覧に実在しない API: %s %s", target.method(), target.pathPattern())
                    .contains(target.method() + " " + target.pathPattern());
        }
    }

    @Test
    @DisplayName("対象の GET（開放中）: 有効なスコープと ADMIN で 200、応答ヘッダ OPEN と no-store が付く")
    void 対象のGETは開放中にOPENを返す() throws Exception {
        assertSuccessWithHeader("OPEN");
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("対象の GET（閉鎖中）: 有効なスコープと ADMIN で 200、応答ヘッダ CLOSED と no-store が付く")
    void 対象のGETは閉鎖中にCLOSEDを返す() throws Exception {
        assertSuccessWithHeader("CLOSED");
    }

    @Test
    @DisplayName("例外の応答（存在しないスコープの 404・認可の拒否など）にも付く")
    void 例外の応答にも残る() throws Exception {
        for (String path : new String[]{
                "/api/v1/teams/a47-t0-no-such-team/modules",
                "/api/v1/teams/a47-t0-no-such-team/permission-groups",
                "/api/v1/organizations/a47-t0-no-such-org/feature-display-policies",
                "/api/v1/admin/member-permissions"}) {
            MvcResult result = mockMvc.perform(get(path).with(loginUser())).andReturn();
            assertThat(result.getResponse().getStatus()).as(path).isGreaterThanOrEqualTo(400);
            assertThat(result.getResponse().getHeader(HEADER)).as(path).isIn("OPEN", "CLOSED");
        }
    }

    @Test
    @DisplayName("一覧に無い API には付かない（通知設定・認証・公開フラグなど）")
    void 対象外には付かない() throws Exception {
        for (String path : new String[]{"/api/v1/notification-settings", "/api/v1/notification-preferences",
                "/api/v1/modules", "/api/v1/public/feature-flags"}) {
            MvcResult result = mockMvc.perform(get(path).with(loginUser())).andReturn();
            assertThat(result.getResponse().getHeader(HEADER)).as(path).isNull();
        }
    }

    @Test
    @DisplayName("未認証（Security で 401 になる）には付かない")
    void 未認証には付かない() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/permissions")).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(401);
        assertThat(result.getResponse().getHeader(HEADER)).isNull();
    }

    @Test
    @DisplayName("CORS: 応答ヘッダ X-Extended-Scope-View を FE に公開する")
    void CORSで応答ヘッダを公開する() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/permissions").with(loginUser())
                .header(HttpHeaders.ORIGIN, ORIGIN)).andReturn();
        assertThat(result.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS))
                .isNotNull().containsIgnoringCase(HEADER);
    }

    @Test
    @DisplayName("CORS: プリフライトで要求ヘッダ X-Extended-Scope-View を許可する")
    void CORSで要求ヘッダを許可する() throws Exception {
        MvcResult result = mockMvc.perform(options("/api/v1/admin/member-permissions")
                .header(HttpHeaders.ORIGIN, ORIGIN)
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, HttpMethod.PUT.name())
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "content-type," + HEADER.toLowerCase()))
                .andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(result.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_HEADERS))
                .isNotNull().containsIgnoringCase(HEADER);
        assertThat(result.getResponse().getHeader(HEADER)).isNull();
    }
}
