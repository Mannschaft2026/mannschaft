package com.mannschaft.app.role;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.role.entity.PermissionGroupEntity;
import com.mannschaft.app.role.entity.UserPermissionGroupEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import com.mannschaft.app.team.entity.TeamEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261020-1558 ②: 所属だけの MEMBER（{@code memberships} の行だけで {@code user_roles} 行が無い人）を、
 * HTTP の入口（{@code PATCH /api/v1/{organizations|teams}/{slug}/members/{userId}/role}）で直接昇格できること
 * （AC-12・13・13a・13b）と、操作者ごとの可否（AC-14）・部外者が対象の場合（AC-15）を守る契約試験。
 *
 * <p>欠陥そのものは #5696 で解消済みのため、赤を経ない「守る試験」である。実 Security フィルタ・実 MySQL・実 Service を通す。
 * 対象 U は試験するスコープごと・ケースごとに別の人として作る。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261020-1558 所属だけの MEMBER の直接昇格（HTTP 契約）")
class RoleChangeDirectPromotionHttpIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AccessControlService accessControlService;

    @PersistenceContext
    private EntityManager em;

    private long nextUserId;
    private Long orgId;
    private String orgSlug;
    private Long teamId;
    private String teamSlug;
    /** 操作者の記号 → user_id。XA・XD+・XD−・XM・YA は組織、TA・TD+・TD−・TM・TA2 はチーム、SA は共通。 */
    private final Map<String, Long> actors = new HashMap<>();

    @BeforeEach
    void setUp() {
        nextUserId = 940_000_000L + ThreadLocalRandom.current().nextLong(1, 50_000_000L);
        for (String role : List.of("ADMIN", "DEPUTY_ADMIN", "MEMBER", "SUPPORTER", "GUEST", "SYSTEM_ADMIN")) {
            RoleSeedSupport.ensureCanonical(em, role);
        }
        String nonce = Long.toString(nextUserId, Character.MAX_RADIX);
        orgSlug = "rcpx-" + nonce;
        teamSlug = "rcpt-" + nonce;
        orgId = insertOrganization("直接昇格の組織X" + nonce, orgSlug);
        teamId = insertTeam("直接昇格のチームT" + nonce, teamSlug);
        Long otherOrgId = insertOrganization("直接昇格の組織Y" + nonce, "rcpy-" + nonce);
        Long otherTeamId = insertTeam("直接昇格のチームT2" + nonce, "rcpu-" + nonce);

        actors.put("XA", operator(ScopeType.ORGANIZATION, orgId, "ADMIN"));
        actors.put("XD+", operator(ScopeType.ORGANIZATION, orgId, "DEPUTY_ADMIN"));
        actors.put("XD-", operator(ScopeType.ORGANIZATION, orgId, "DEPUTY_ADMIN"));
        actors.put("XM", operator(ScopeType.ORGANIZATION, orgId, null));
        actors.put("YA", operator(ScopeType.ORGANIZATION, otherOrgId, "ADMIN"));
        actors.put("TA", operator(ScopeType.TEAM, teamId, "ADMIN"));
        actors.put("TD+", operator(ScopeType.TEAM, teamId, "DEPUTY_ADMIN"));
        actors.put("TD-", operator(ScopeType.TEAM, teamId, "DEPUTY_ADMIN"));
        actors.put("TM", operator(ScopeType.TEAM, teamId, null));
        actors.put("TA2", operator(ScopeType.TEAM, otherTeamId, "ADMIN"));
        Long systemAdmin = newUser();
        MembershipTestHelper.insertUserRole(em, systemAdmin, "SYSTEM_ADMIN", null, null);
        actors.put("SA", systemAdmin);

        assign(actors.get("XD+"), ScopeType.ORGANIZATION, PermissionGroupEntity.TargetRole.DEPUTY_ADMIN);
        assign(actors.get("TD+"), ScopeType.TEAM, PermissionGroupEntity.TargetRole.DEPUTY_ADMIN);
        em.flush();
        em.clear();
    }

    // ───────── AC-12・13・13a・13b: 独立した 4 ケース ─────────

    @ParameterizedTest(name = "{0}: {1} が所属だけの MEMBER を {2} に昇格できる")
    @CsvSource({
            "ORGANIZATION, XA, DEPUTY_ADMIN",
            "ORGANIZATION, XA, ADMIN",
            "TEAM, TA, DEPUTY_ADMIN",
            "TEAM, TA, ADMIN",
    })
    void directPromotionOfMembershipOnlyMember(ScopeType scope, String operator, String targetRole)
            throws Exception {
        Long target = membershipOnlyMember(scope);
        assertThat(userRoleNames(target, scope)).as("事前: user_roles の行は 0 件").isEmpty();
        List<String> membershipBefore = membershipRows(target);

        changeRole(scope, actors.get(operator), target, targetRole).andExpect(status().isOk());

        assertPromoted(target, scope, targetRole, membershipBefore);
    }

    // ───────── AC-14: 操作者の行 ─────────

    @ParameterizedTest(name = "{0}: {1} → {2}（U の割当={3}）は {4} {5}")
    @CsvSource(nullValues = "-", value = {
            "ORGANIZATION, XD+, DEPUTY_ADMIN, false, 200, -",
            "ORGANIZATION, XD-, DEPUTY_ADMIN, false, 200, -",
            "ORGANIZATION, XD+, ADMIN, false, 403, COMMON_002",
            "ORGANIZATION, XD-, ADMIN, false, 403, COMMON_002",
            "ORGANIZATION, XD+, DEPUTY_ADMIN, true, 403, ROLE_021",
            "ORGANIZATION, XD-, DEPUTY_ADMIN, true, 403, ROLE_021",
            "ORGANIZATION, XD+, ADMIN, true, 403, COMMON_002",
            "ORGANIZATION, XD-, ADMIN, true, 403, COMMON_002",
            "ORGANIZATION, XM, DEPUTY_ADMIN, false, 403, COMMON_002",
            "ORGANIZATION, XM, ADMIN, false, 403, COMMON_002",
            "ORGANIZATION, YA, DEPUTY_ADMIN, false, 403, COMMON_002",
            "ORGANIZATION, YA, ADMIN, false, 403, COMMON_002",
            "ORGANIZATION, SA, DEPUTY_ADMIN, false, 403, COMMON_002",
            "ORGANIZATION, SA, ADMIN, false, 403, COMMON_002",
            "TEAM, TD+, DEPUTY_ADMIN, false, 200, -",
            "TEAM, TD-, DEPUTY_ADMIN, false, 200, -",
            "TEAM, TD+, ADMIN, false, 403, COMMON_002",
            "TEAM, TD-, ADMIN, false, 403, COMMON_002",
            "TEAM, TD+, DEPUTY_ADMIN, true, 403, ROLE_021",
            "TEAM, TD-, DEPUTY_ADMIN, true, 403, ROLE_021",
            "TEAM, TD+, ADMIN, true, 403, COMMON_002",
            "TEAM, TD-, ADMIN, true, 403, COMMON_002",
            "TEAM, TM, DEPUTY_ADMIN, false, 403, COMMON_002",
            "TEAM, TM, ADMIN, false, 403, COMMON_002",
            "TEAM, TA2, DEPUTY_ADMIN, false, 403, COMMON_002",
            "TEAM, TA2, ADMIN, false, 403, COMMON_002",
            "TEAM, SA, DEPUTY_ADMIN, false, 403, COMMON_002",
            "TEAM, SA, ADMIN, false, 403, COMMON_002",
    })
    void operatorMatrix(ScopeType scope, String operator, String targetRole, boolean assigned,
                        int expectedStatus, String expectedCode) throws Exception {
        Long target = membershipOnlyMember(scope);
        if (assigned) {
            assign(target, scope, PermissionGroupEntity.TargetRole.MEMBER);
            em.flush();
            em.clear();
        }
        List<String> membershipBefore = membershipRows(target);
        long assignmentsBefore = assignmentCount(target);

        ResultActions result = changeRole(scope, actors.get(operator), target, targetRole)
                .andExpect(status().is(expectedStatus));

        if (expectedCode == null) {
            assertPromoted(target, scope, targetRole, membershipBefore);
        } else {
            result.andExpect(jsonPath("$.error.code").value(expectedCode));
            assertThat(userRoleNames(target, scope)).isEmpty();
            assertThat(membershipRows(target)).isEqualTo(membershipBefore);
            assertThat(assignmentCount(target)).isEqualTo(assignmentsBefore);
        }
    }

    // ───────── AC-15: 在籍もロールも無い部外者が対象 ─────────

    @ParameterizedTest(name = "{0}: 部外者を {2} にする操作は 404 ROLE_001 で何も作られない")
    @CsvSource({
            "ORGANIZATION, XA, DEPUTY_ADMIN",
            "ORGANIZATION, XA, ADMIN",
            "TEAM, TA, DEPUTY_ADMIN",
            "TEAM, TA, ADMIN",
    })
    void outsiderTargetIsNotFound(ScopeType scope, String operator, String targetRole) throws Exception {
        Long outsider = newUser();
        em.flush();
        em.clear();

        changeRole(scope, actors.get(operator), outsider, targetRole)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("ROLE_001"));

        assertThat(userRoleNames(outsider, scope)).isEmpty();
        assertThat(membershipRows(outsider)).isEmpty();
    }

    // ───────── helper ─────────

    private ResultActions changeRole(ScopeType scope, Long operatorId, Long targetId, String roleName)
            throws Exception {
        String path = scope == ScopeType.ORGANIZATION
                ? "/api/v1/organizations/{slug}/members/{userId}/role"
                : "/api/v1/teams/{slug}/members/{userId}/role";
        return mockMvc.perform(patch(path, scope == ScopeType.ORGANIZATION ? orgSlug : teamSlug, targetId)
                .with(user(operatorId.toString()))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"roleId\":" + roleId(roleName) + "}"));
    }

    private void assertPromoted(Long target, ScopeType scope, String roleName, List<String> membershipBefore) {
        assertThat(userRoleNames(target, scope)).as("user_roles は 1 件").containsExactly(roleName);
        assertThat(accessControlService.resolveEffectiveRoleName(target, scopeId(scope), scope.name()))
                .isEqualTo(roleName);
        assertThat(membershipRows(target)).as("元の在籍行（同じ id・left_at IS NULL・MEMBER）がそのまま残る")
                .isEqualTo(membershipBefore);
    }

    private Long scopeId(ScopeType scope) {
        return scope == ScopeType.ORGANIZATION ? orgId : teamId;
    }

    private Long newUser() {
        Long id = nextUserId++;
        MembershipTestHelper.insertActiveUser(em, id);
        return id;
    }

    /** 在籍（MEMBER）と、roleName があれば user_roles の権限ロールを持つ操作者。 */
    private Long operator(ScopeType scope, Long id, String roleName) {
        Long userId = newUser();
        MembershipTestHelper.insertMembership(em, userId, scope, id, RoleKind.MEMBER);
        if (roleName != null) {
            MembershipTestHelper.insertUserRole(em, userId, roleName,
                    scope == ScopeType.TEAM ? id : null, scope == ScopeType.ORGANIZATION ? id : null);
        }
        return userId;
    }

    private Long membershipOnlyMember(ScopeType scope) {
        Long userId = operator(scope, scopeId(scope), null);
        em.flush();
        em.clear();
        return userId;
    }

    private void assign(Long userId, ScopeType scope, PermissionGroupEntity.TargetRole targetRole) {
        var builder = PermissionGroupEntity.builder()
                .name("直接昇格の権限グループ" + userId)
                .targetRole(targetRole);
        if (scope == ScopeType.TEAM) {
            builder.teamId(teamId);
        } else {
            builder.organizationId(orgId);
        }
        PermissionGroupEntity group = builder.build();
        em.persist(group);
        em.persist(UserPermissionGroupEntity.builder().userId(userId).groupId(group.getId()).build());
        em.flush();
    }

    private Long insertOrganization(String name, String slug) {
        OrganizationEntity org = OrganizationEntity.builder()
                .slug(slug)
                .name(name)
                .orgType(OrganizationEntity.OrgType.OTHER)
                .visibility(OrganizationEntity.Visibility.PUBLIC)
                .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE)
                .supporterEnabled(false)
                .build();
        em.persist(org);
        em.flush();
        return org.getId();
    }

    private Long insertTeam(String name, String slug) {
        TeamEntity team = TeamEntity.builder()
                .slug(slug)
                .name(name)
                .visibility(TeamEntity.Visibility.MEMBERS_AND_ABOVE)
                .supporterEnabled(false)
                .build();
        em.persist(team);
        em.flush();
        return team.getId();
    }

    private Long roleId(String name) {
        return ((Number) em.createNativeQuery("SELECT id FROM roles WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    @SuppressWarnings("unchecked")
    private List<String> userRoleNames(Long userId, ScopeType scope) {
        em.flush();
        em.clear();
        String column = scope == ScopeType.TEAM ? "team_id" : "organization_id";
        return em.createNativeQuery("SELECT r.name FROM user_roles ur JOIN roles r ON r.id = ur.role_id "
                        + "WHERE ur.user_id = :uid AND ur." + column + " = :sid")
                .setParameter("uid", userId)
                .setParameter("sid", scopeId(scope))
                .getResultList();
    }

    /** 対象の在籍行すべて（終了済みも含む）。id・区分・left_at の有無を 1 行 1 文字列にする。 */
    @SuppressWarnings("unchecked")
    private List<String> membershipRows(Long userId) {
        em.flush();
        em.clear();
        return ((List<Object[]>) em.createNativeQuery("SELECT id, scope_type, scope_id, role_kind, left_at "
                        + "FROM memberships WHERE user_id = :uid ORDER BY id")
                .setParameter("uid", userId)
                .getResultList()).stream()
                .map(row -> row[0] + ":" + row[1] + ":" + row[2] + ":" + row[3]
                        + ":" + (row[4] == null ? "active" : "left"))
                .toList();
    }

    private long assignmentCount(Long userId) {
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM user_permission_groups WHERE user_id = :uid")
                .setParameter("uid", userId)
                .getSingleResult()).longValue();
    }
}
