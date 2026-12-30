package com.mannschaft.app.template;

import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * サポーターのモジュール一覧の取得（CMP-261226-0029 A-10）。
 *
 * <p>サイドバーは、サポーターに安否確認の入口を出すときにもモジュール一覧を取得する。取得の可否は在籍
 * （{@code memberships}）で決まり、非公開（MEMBERS_AND_ABOVE）のチームだけは正式メンバー以上に限る
 * （{@code ScopeContentAccessGate}）。組織にはこの上限が無い。認可は差し替えず実物を通す。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("サポーターのモジュール一覧の取得（CMP-261226-0029 A-10）")
class SupporterModuleListContractIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @PersistenceContext
    private EntityManager em;

    @ParameterizedTest(name = "{0} の {1}: 在籍中のサポーターは {2}")
    @CsvSource({
            "TEAM, PUBLIC, 200",
            "TEAM, SUPPORTERS_AND_ABOVE, 200",
            "TEAM, MEMBERS_AND_ABOVE, 403",
            "ORGANIZATION, PUBLIC, 200",
            "ORGANIZATION, PRIVATE, 200",
    })
    @DisplayName("A-10: 在籍中のサポーターは、公開チームと組織（公開・非公開）で取得でき、非公開チームでは 403")
    void 在籍中のサポーター(ScopeType scopeType, String visibility, int expected) throws Exception {
        Scope scope = insertScope(scopeType, visibility);
        Long supporterId = insertUser();
        MembershipTestHelper.insertMembership(em, supporterId, scopeType, scope.id(), RoleKind.SUPPORTER);
        em.flush();
        em.clear();

        var result = requestModules(scopeType, scope, supporterId).andExpect(status().is(expected));
        if (expected == 200) {
            result.andExpect(jsonPath("$.data").isArray());
        }
    }

    @ParameterizedTest(name = "{0} の {1}")
    @CsvSource({"TEAM, PUBLIC", "TEAM, MEMBERS_AND_ABOVE", "ORGANIZATION, PUBLIC", "ORGANIZATION, PRIVATE"})
    @DisplayName("A-11: 別のスコープのサポーターと、解除済みのサポーターは 403")
    void 在籍していないサポーター(ScopeType scopeType, String visibility) throws Exception {
        Scope scope = insertScope(scopeType, visibility);
        Scope another = insertScope(scopeType, "PUBLIC");
        Long outsiderId = insertUser();
        MembershipTestHelper.insertMembership(em, outsiderId, scopeType, another.id(), RoleKind.SUPPORTER);
        Long leftId = insertUser();
        MembershipTestHelper.insertMembership(em, leftId, scopeType, scope.id(), RoleKind.SUPPORTER);
        em.createNativeQuery("UPDATE memberships SET left_at = NOW() "
                        + "WHERE user_id = :uid AND scope_type = :st AND scope_id = :sid")
                .setParameter("uid", leftId).setParameter("st", scopeType.name())
                .setParameter("sid", scope.id()).executeUpdate();
        em.flush();
        em.clear();

        requestModules(scopeType, scope, outsiderId).andExpect(status().isForbidden());
        requestModules(scopeType, scope, leftId).andExpect(status().isForbidden());
    }

    private record Scope(Long id, String slug) { }

    private org.springframework.test.web.servlet.ResultActions requestModules(
            ScopeType scopeType, Scope scope, Long userId) throws Exception {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
        String base = scopeType == ScopeType.TEAM ? "teams" : "organizations";
        return mockMvc.perform(get("/api/v1/" + base + "/{slug}/modules", scope.slug()));
    }

    private Scope insertScope(ScopeType scopeType, String visibility) {
        String slug = "sml-" + nonce();
        boolean team = scopeType == ScopeType.TEAM;
        String table = team ? "teams" : "organizations";
        em.createNativeQuery(team
                        ? "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) VALUES (:slug, :visibility, 1, 0, 0, :slug, NOW(), NOW())"
                        : "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                                + "supporter_enabled, version, slug, created_at, updated_at) "
                                + "VALUES (:slug, 'OTHER', :visibility, 'NONE', 1, 0, :slug, NOW(), NOW())")
                .setParameter("slug", slug).setParameter("visibility", visibility).executeUpdate();
        Number id = (Number) em.createNativeQuery("SELECT id FROM " + table + " WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult();
        return new Scope(id.longValue(), slug);
    }

    private Long insertUser() {
        String email = "sml-" + nonce() + "@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery("INSERT INTO users ("
                        + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                        + "is_searchable, handle_searchable, contact_approval_required, "
                        + "online_visibility, dm_receive_from, encryption_key_version, "
                        + "locale, timezone, reporting_restricted, follow_list_visibility, "
                        + "care_notification_enabled, offline_only, created_at, updated_at) "
                        + "VALUES (:email, :emailLookup, 'サポーター', 'テスト', 'サポーター', 'ACTIVE', "
                        + "1, 1, 1, 'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                        + "1, 0, NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private static String nonce() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }
}
