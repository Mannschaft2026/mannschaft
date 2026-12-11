package com.mannschaft.app.support.test.scopecontent;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.ScopeContentMatrixTable.Route;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DynamicTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * CMP-261124-0159 PR-W10: 掃討（その他）の Matrix IT の共通部品。
 *
 * <p>基底 {@link AbstractScopeContentAccessMatrixIT} の 8 区分に加えて、次の 2 区分を検査する（兄弟 PR の検分指摘）。</p>
 * <ul>
 *   <li><b>ロールだけ残った元管理者</b>: 在籍（memberships）を失い、{@code user_roles} に ADMIN だけ残った利用者。
 *       ADMIN / DEPUTY_ADMIN・権限の判定はロールだけで通るため、非公開チームの中身はこの経路にも上限を AND し、部外者と同一応答にする。</li>
 *   <li><b>親組織の ADMIN</b>: 非公開チームに在籍しない親組織の管理者。チームの中身は部外者と同一応答（F00 §20 AC-0159-109 の前提）。</li>
 * </ul>
 * <p>そのほか、管理者向けの権限（MANAGE_FRIEND_TEAMS 等）を ADMIN の既定付与として冪等に用意し（本番の role_permissions と同じ
 * is_default=1）、作った行だけを後始末で消す（既存の行は触らない）。</p>
 */
public abstract class AbstractW10ScopeContentMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Autowired private PlatformTransactionManager w10TransactionManager;

    private Long roleOnlyAdminId;
    private final List<String> createdPermissions = new ArrayList<>();

    /**
     * ロールだけ残った元管理者を作る（seed から呼ぶ。フィクスチャの利用者帯のうち未使用の番号を使う）。
     */
    protected void seedRoleOnlyAdmin(ScopeContentFixture fx) {
        roleOnlyAdminId = fx.user(Actor.ADMIN) - Actor.ADMIN.ordinal() + 15;
        MembershipTestHelper.insertActiveUser(em, roleOnlyAdminId);
        MembershipTestHelper.insertUserRole(em, roleOnlyAdminId, "ADMIN", fx.teamId, null);
        em.flush();
    }

    /**
     * 権限を ADMIN の既定付与として用意する（無ければ作る。作った行だけ後始末で消す）。
     */
    protected void seedAdminDefaultPermission(String permission) {
        // ADMIN ロール行を確実に用意する（フィクスチャが ADMIN の user_roles を張る時点で作られている）
        Number exists = (Number) em.createNativeQuery("SELECT COUNT(*) FROM permissions WHERE name = :p")
                .setParameter("p", permission).getSingleResult();
        if (exists.longValue() == 0) {
            em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                            + "VALUES (:p, :p, 'TEAM', UTC_TIMESTAMP(), UTC_TIMESTAMP())")
                    .setParameter("p", permission).executeUpdate();
            createdPermissions.add(permission);
        }
        em.createNativeQuery("INSERT INTO role_permissions (role_id, permission_id, is_default, created_at) "
                        + "SELECT r.id, p.id, 1, UTC_TIMESTAMP() FROM roles r CROSS JOIN permissions p "
                        + "WHERE r.name = 'ADMIN' AND p.name = :p "
                        + "AND NOT EXISTS (SELECT 1 FROM role_permissions rp "
                        + "                WHERE rp.role_id = r.id AND rp.permission_id = p.id)")
                .setParameter("p", permission).executeUpdate();
        em.flush();
    }

    @AfterEach
    void deleteW10Rows() {
        new TransactionTemplate(w10TransactionManager).executeWithoutResult(t -> {
            if (roleOnlyAdminId != null) {
                em.createNativeQuery("DELETE FROM user_roles WHERE user_id = :u").setParameter("u", roleOnlyAdminId)
                        .executeUpdate();
                em.createNativeQuery("DELETE FROM memberships WHERE user_id = :u").setParameter("u", roleOnlyAdminId)
                        .executeUpdate();
                em.createNativeQuery("DELETE FROM users WHERE id = :u").setParameter("u", roleOnlyAdminId)
                        .executeUpdate();
            }
            for (String permission : createdPermissions) {
                em.createNativeQuery("DELETE rp FROM role_permissions rp JOIN permissions p ON p.id = rp.permission_id "
                        + "WHERE p.name = :p").setParameter("p", permission).executeUpdate();
                em.createNativeQuery("DELETE FROM permissions WHERE name = :p").setParameter("p", permission)
                        .executeUpdate();
            }
        });
        roleOnlyAdminId = null;
        createdPermissions.clear();
    }

    /**
     * 表のうち {@code routeIds} の経路について、ロールだけ残った元管理者と非在籍の親組織 ADMIN が部外者と同一応答であること。
     * 部外者の応答は拒否（403/404 と error.code）であることも独立に確かめる。
     */
    protected Stream<DynamicTest> roleOnlyAdminAndParentOrgAdminAreOutsiders(Set<String> routeIds) {
        ScopeContentMatrixTable table = ScopeContentMatrixTable.load(matrixFile());
        List<DynamicTest> tests = new ArrayList<>();
        for (Route route : table.routes()) {
            if (!routeIds.contains(route.id())) {
                continue;
            }
            tests.add(DynamicTest.dynamicTest(route.id() + " ロールだけ残った元管理者・親組織 ADMIN は部外者と同一応答", () -> {
                assertThat(roleOnlyAdminId).as("seedRoleOnlyAdmin を seed で呼ぶこと").isNotNull();
                Response outsider = perform(route, Actor.OUTSIDER);
                assertThat(isRejection(outsider)).as("%s 部外者は拒否: %s", route.id(), outsider).isTrue();
                Response roleOnly = performAsUser(route, roleOnlyAdminId);
                assertThat(sameAsOutsider(roleOnly, outsider))
                        .as("%s ロールだけ残った元管理者: actual=%s outsider=%s", route.id(), roleOnly, outsider).isTrue();
                Response parentOrgAdmin = perform(route, Actor.PARENT_ORG_ADMIN);
                assertThat(sameAsOutsider(parentOrgAdmin, outsider))
                        .as("%s 親組織 ADMIN: actual=%s outsider=%s", route.id(), parentOrgAdmin, outsider).isTrue();
            }));
        }
        assertThat(tests).as("指定した経路が表にある").hasSize(routeIds.size());
        return tests.stream();
    }

    /**
     * IDOR 検査: 非公開チームの URL で別チーム（他スコープ）のデータ ID を引いた応答が、不在 ID の応答と status・error.code・
     * error.message まで一致し、かつ拒否であること（URL のスコープで認可して ID だけで取得する経路の検出）。
     */
    protected void assertOtherTeamIdIsConcealed(String pathTemplate, String paramName, String otherTeamId, Actor actor)
            throws Exception {
        Route present = new Route("idor", "GET", pathTemplate, Map.of(paramName, otherTeamId), Map.of());
        Route absent = new Route("idor", "GET", pathTemplate, Map.of(paramName, "999999999"), Map.of());
        Response other = perform(present, actor);
        Response missing = perform(absent, actor);
        assertThat(isRejection(missing)).as("不在 ID の応答は拒否: %s", missing).isTrue();
        assertThat(sameAsOutsider(other, missing)).as("別チームの ID は不在と同一応答: other=%s missing=%s", other, missing)
                .isTrue();
    }

    /** 任意の利用者 ID で経路を叩く（基底の perform と同じ組み立て）。 */
    protected Response performAsUser(Route route, Long userId) throws Exception {
        String path = route.path()
                .replace("{teamId}", String.valueOf(fixture.teamId))
                .replace("{id}", String.valueOf(fixture.teamId))
                .replace("{slug}", fixture.teamSlug)
                .replace("{orgId}", String.valueOf(fixture.parentOrgId));
        for (Map.Entry<String, String> p : route.params().entrySet()) {
            String value = p.getValue().startsWith("@") ? resolveParam(p.getKey(), p.getValue()) : p.getValue();
            path = path.replace("{" + p.getKey() + "}", value);
        }
        MockHttpServletRequestBuilder builder = request(HttpMethod.valueOf(route.method()), path)
                .with(user(String.valueOf(userId)));
        MvcResult result = mvc.perform(builder).andReturn();
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        String code = null;
        String message = null;
        if (!body.isBlank() && body.trim().startsWith("{")) {
            JsonNode error = objectMapper.readTree(body).path("error");
            code = error.path("code").isMissingNode() ? null : error.path("code").asText();
            message = error.path("message").isMissingNode() ? null : error.path("message").asText();
        }
        return new Response(result.getResponse().getStatus(), code, message, body);
    }
}
