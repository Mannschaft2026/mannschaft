package com.mannschaft.app.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.featuregate.FeatureGateErrorCode;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.role.RoleErrorCode;
import com.mannschaft.app.role.dto.RoleChangeRequest;
import com.mannschaft.app.role.service.RolePermissionCacheGenerationService;
import com.mannschaft.app.role.service.RoleService;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import jakarta.persistence.NoResultException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

/**
 * CMP-261212-1852（ロール変更で SUPPORTER にしても所属が MEMBER のまま）の追補の実 HTTP・実 DB 試験。
 *
 * <ul>
 *   <li><b>閉鎖中（先行リリース）</b>: early_release A3-4「閉鎖中に新しい応援者を作らない」。ロール変更
 *       （チーム・組織・管理ダッシュボードの 3 入口）で SUPPORTER への変更は 403 FEATURE_GATE_001 で、ロール・在籍・
 *       認可キャッシュの世代は変わらない。他のロール間の変更（MEMBER⇔DEPUTY_ADMIN・→GUEST）は巻き込まない。
 *       権限のない操作者・他テナントの ADMIN には閉鎖を示さず、従来どおり 403 COMMON_002。</li>
 *   <li><b>1852 の実機の形（開放中）</b>: 公開チーム・公開組織のメンバー限定記事を、MEMBER→SUPPORTER（または GUEST）に
 *       降格した後は読めない（降格前は読める）。</li>
 * </ul>
 *
 * <p>土台は {@link AbstractGlobalSearchIT}（実 JWT・実 Security フィルタを通す MockMvc。前例:
 * {@code SupporterInviteClosureIT}・{@code InviteJoinRoleKindIT}）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261212-1852 ロール変更の SUPPORTER 化: 閉鎖中の拒否と降格後の閲覧")
class RoleChangeSupporterGateIT extends AbstractGlobalSearchIT {

    private static final String GATE = FeatureGateErrorCode.FEATURE_GATE_001.getCode();
    private static final String FORBIDDEN = CommonErrorCode.COMMON_002.getCode();

    @Autowired private JdbcTemplate jdbc;
    @Autowired private RoleService roleService;
    @Autowired private RolePermissionCacheGenerationService generationService;

    private final List<Long> articleIds = new ArrayList<>();
    private final List<Long> fixtureUserIds = new ArrayList<>();
    private final List<String[]> generationScopes = new ArrayList<>();

    @AfterEach
    void cleanUpFixtures() {
        for (Long id : articleIds) {
            jdbc.update("DELETE FROM blog_posts WHERE id = ?", id);
        }
        for (Long userId : fixtureUserIds) {
            jdbc.update("DELETE FROM audit_logs WHERE user_id = ? OR target_user_id = ?", userId, userId);
            jdbc.update("DELETE i FROM my_scope_folder_items i JOIN my_scope_folders f ON f.id = i.folder_id "
                    + "WHERE f.user_id = ?", userId);
            jdbc.update("DELETE FROM my_scope_folders WHERE user_id = ?", userId);
        }
        for (String[] scope : generationScopes) {
            jdbc.update("DELETE FROM role_permission_cache_generations WHERE scope_type = ? AND scope_id = ?",
                    scope[0], Long.valueOf(scope[1]));
        }
        articleIds.clear();
        fixtureUserIds.clear();
        generationScopes.clear();
    }

    // ───────── 閉鎖中: SUPPORTER への変更は 3 入口とも 403 FEATURE_GATE_001・何も変えない（AC-1852-2） ─────────

    @Test
    @ExtendedScopeClosed
    @DisplayName("T1 閉鎖中: 公開チームの ADMIN が PATCH /teams/{slug}/members/{id}/role で MEMBER→SUPPORTER は 403 FEATURE_GATE_001。ロール・在籍・世代は不変")
    void 閉鎖中はチームでSUPPORTERへ変更できない() throws Exception {
        Scope s = scope("TEAM");
        long generationBefore = generation(s);
        Map<String, List<String>> before = snapshot(s, s.memberId);

        MockHttpServletResponse res = changeViaScopeApi(s, s.memberId, "SUPPORTER", s.adminId);

        assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(403);
        assertThat(code(res)).isEqualTo(GATE);
        assertThat(snapshot(s, s.memberId)).isEqualTo(before);
        assertThat(generation(s)).as("認可キャッシュの世代は進まない").isEqualTo(generationBefore);
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("T2 閉鎖中: 公開組織の ADMIN が PATCH /organizations/{slug}/members/{id}/role で MEMBER→SUPPORTER は 403 FEATURE_GATE_001。何も変わらない")
    void 閉鎖中は組織でSUPPORTERへ変更できない() throws Exception {
        Scope s = scope("ORGANIZATION");
        long generationBefore = generation(s);
        Map<String, List<String>> before = snapshot(s, s.memberId);

        MockHttpServletResponse res = changeViaScopeApi(s, s.memberId, "SUPPORTER", s.adminId);

        assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(403);
        assertThat(code(res)).isEqualTo(GATE);
        assertThat(snapshot(s, s.memberId)).isEqualTo(before);
        assertThat(generation(s)).isEqualTo(generationBefore);
    }

    @ParameterizedTest
    @ValueSource(strings = {"TEAM", "ORGANIZATION"})
    @ExtendedScopeClosed
    @DisplayName("T3 閉鎖中: 管理ダッシュボード PATCH /admin/dashboard/users/{id}/role でも SUPPORTER は 403 FEATURE_GATE_001。何も変わらない")
    void 閉鎖中は管理ダッシュボードでもSUPPORTERへ変更できない(String type) throws Exception {
        Scope s = scope(type);
        long generationBefore = generation(s);
        Map<String, List<String>> before = snapshot(s, s.memberId);

        MockHttpServletResponse res = changeViaDashboard(s, s.memberId, "SUPPORTER", s.adminId);

        assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(403);
        assertThat(code(res)).isEqualTo(GATE);
        assertThat(snapshot(s, s.memberId)).isEqualTo(before);
        assertThat(generation(s)).isEqualTo(generationBefore);
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("T1' 閉鎖中: 所属だけのサポーター・DEPUTY_ADMIN を SUPPORTER にする変更も 403 FEATURE_GATE_001（対象の区分に依らない）")
    void 閉鎖中は対象の区分に依らずSUPPORTERへ変更できない() throws Exception {
        Scope s = scope("TEAM");
        for (Long target : List.of(s.deputyId, s.supporterId)) {
            Map<String, List<String>> before = snapshot(s, target);
            MockHttpServletResponse res = changeViaScopeApi(s, target, "SUPPORTER", s.adminId);
            assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(403);
            assertThat(code(res)).isEqualTo(GATE);
            assertThat(snapshot(s, target)).isEqualTo(before);
        }
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("T1'' 閉鎖中: 非公開チームでも SUPPORTER への変更は FEATURE_GATE_001（閉鎖は全体にかかるため TEAM_073 より先）")
    void 閉鎖中は非公開チームでもFEATURE_GATE_001() throws Exception {
        Scope s = scope("TEAM");
        jdbc.update("UPDATE teams SET visibility = 'MEMBERS_AND_ABOVE' WHERE id = ?", s.id);
        Map<String, List<String>> before = snapshot(s, s.memberId);

        MockHttpServletResponse res = changeViaScopeApi(s, s.memberId, "SUPPORTER", s.adminId);

        assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(403);
        assertThat(code(res)).isEqualTo(GATE);
        assertThat(snapshot(s, s.memberId)).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"TEAM", "ORGANIZATION"})
    @ExtendedScopeClosed
    @DisplayName("T4 閉鎖中でも MEMBER→DEPUTY_ADMIN→MEMBER・MEMBER→GUEST は従来どおり 200（閉鎖は SUPPORTER だけにかかる）")
    void 閉鎖中もSUPPORTER以外のロール変更は従来どおり(String type) throws Exception {
        Scope s = scope(type);

        assertThat(changeViaScopeApi(s, s.memberId, "DEPUTY_ADMIN", s.adminId).getStatus()).isEqualTo(200);
        assertThat(snapshot(s, s.memberId)).isEqualTo(Map.of("memberships", List.of("MEMBER"),
                "userRoles", List.of("DEPUTY_ADMIN")));
        assertThat(changeViaDashboard(s, s.memberId, "MEMBER", s.adminId).getStatus()).isEqualTo(200);
        assertThat(snapshot(s, s.memberId)).isEqualTo(Map.of("memberships", List.of("MEMBER"),
                "userRoles", List.of("MEMBER")));
        assertThat(changeViaScopeApi(s, s.memberId, "GUEST", s.adminId).getStatus()).isEqualTo(200);
        assertThat(snapshot(s, s.memberId)).isEqualTo(Map.of("memberships", List.of(), "userRoles", List.of("GUEST")));
    }

    // ───────── 権限なし・他テナント: 閉鎖中でも閉鎖を示さず従来の COMMON_002（判定順の固定。AC-1852-5） ─────────

    @ParameterizedTest
    @ValueSource(strings = {"TEAM", "ORGANIZATION"})
    @ExtendedScopeClosed
    @DisplayName("T9 閉鎖中: 権限のない操作者（MEMBER・サポーター・部外者）と他テナントの ADMIN は 3 入口とも 403 COMMON_002（FEATURE_GATE_001 を返さない）。何も変わらない")
    void 権限なしと他テナントは閉鎖中でもCOMMON_002(String type) throws Exception {
        Scope s = scope(type);
        Scope other = scope(type);
        Long outsider = fixtureUser("outsider");
        Map<String, List<String>> before = snapshot(s, s.memberId);
        for (Long operator : List.of(s.memberId, s.supporterId, outsider, other.adminId)) {
            for (MockHttpServletResponse res : List.of(
                    changeViaScopeApi(s, s.memberId, "SUPPORTER", operator),
                    changeViaDashboard(s, s.memberId, "SUPPORTER", operator))) {
                assertThat(res.getStatus()).as("operator=%s %s", operator, res.getContentAsString()).isEqualTo(403);
                assertThat(code(res)).as("operator=%s", operator).isEqualTo(FORBIDDEN);
            }
            // Service 層の二重防御も同じ順（入口の認可を経ない呼び出しでも閉鎖を示さない）
            assertThatThrownBy(() -> roleService.changeRole(s.id, s.type, s.memberId,
                    new RoleChangeRequest(roleId("SUPPORTER")), operator))
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.getErrorCode()).as("operator=%s", operator)
                                    .isEqualTo(CommonErrorCode.COMMON_002));
        }
        assertThat(snapshot(s, s.memberId)).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"TEAM", "ORGANIZATION"})
    @ExtendedScopeClosed
    @DisplayName("T9 閉鎖中: DEPUTY_ADMIN が ADMIN を SUPPORTER へ降格しようとすると ROLE_022（ADMIN の降格は ADMIN だけ。閉鎖より先。CMP-261225-1332 で COMMON_002 から変更）")
    void 副管理者によるADMINの降格は閉鎖中でもROLE_022(String type) throws Exception {
        Scope s = scope(type);
        Map<String, List<String>> before = snapshot(s, s.adminId);

        MockHttpServletResponse res = changeViaScopeApi(s, s.adminId, "SUPPORTER", s.deputyId);

        assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(403);
        assertThat(code(res)).isEqualTo(RoleErrorCode.ROLE_022.getCode());
        assertThat(snapshot(s, s.adminId)).isEqualTo(before);
    }

    // ───────── 開放中: 従来どおり SUPPORTER へ変更でき、降格後はメンバー限定の中身を読めない（T7・T8。AC-1852-1） ─────────

    @ParameterizedTest
    @ValueSource(strings = {"TEAM", "ORGANIZATION"})
    @DisplayName("T7/T8 開放中（1852 の実機の形）: 公開スコープのメンバー限定記事を、MEMBER→SUPPORTER 降格の後は読めない（降格前は読める）。在籍は SUPPORTER・user_roles 行なし")
    void 降格したサポーターは公開スコープのメンバー限定記事を読めない(String type) throws Exception {
        Scope s = scope(type);
        String slug = membersOnlyArticle(s);
        assertThat(detailStatus(s, slug, s.memberId)).as("降格前の MEMBER は読める").isEqualTo(200);

        MockHttpServletResponse res = changeViaScopeApi(s, s.memberId, "SUPPORTER", s.adminId);

        assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(200);
        assertThat(snapshot(s, s.memberId)).isEqualTo(Map.of("memberships", List.of("SUPPORTER"),
                "userRoles", List.of()));
        assertThat(detailStatus(s, slug, s.memberId)).as("降格後のサポーターはメンバー限定記事を読めない（秘匿の規約どおり 403/404）")
                .isIn(403, 404);
        assertThat(detailStatus(s, slug, s.adminId)).as("ADMIN は従来どおり読める").isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"TEAM", "ORGANIZATION"})
    @DisplayName("T7/T8 開放中: 管理ダッシュボードから GUEST へ降格しても、公開スコープのメンバー限定記事を読めない（在籍は終わり GUEST 行だけ）")
    void GUESTへ降格した人も公開スコープのメンバー限定記事を読めない(String type) throws Exception {
        Scope s = scope(type);
        String slug = membersOnlyArticle(s);
        assertThat(detailStatus(s, slug, s.memberId)).isEqualTo(200);

        MockHttpServletResponse res = changeViaDashboard(s, s.memberId, "GUEST", s.adminId);

        assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(200);
        assertThat(snapshot(s, s.memberId)).isEqualTo(Map.of("memberships", List.of(), "userRoles", List.of("GUEST")));
        assertThat(detailStatus(s, slug, s.memberId)).isIn(403, 404);
    }

    @ParameterizedTest
    @ValueSource(strings = {"TEAM", "ORGANIZATION"})
    @DisplayName("T9 開放中: 他テナントの ADMIN・権限のない操作者は従来どおり 403 COMMON_002 で、対象はメンバー限定記事を読める（何も変わらない）")
    void 開放中も権限なしと他テナントは変更できない(String type) throws Exception {
        Scope s = scope(type);
        Scope other = scope(type);
        String slug = membersOnlyArticle(s);
        for (Long operator : List.of(s.memberId, s.supporterId, other.adminId)) {
            MockHttpServletResponse res = changeViaScopeApi(s, s.memberId, "SUPPORTER", operator);
            assertThat(res.getStatus()).as("operator=%s %s", operator, res.getContentAsString()).isEqualTo(403);
            assertThat(code(res)).isEqualTo(FORBIDDEN);
        }
        assertThat(snapshot(s, s.memberId)).isEqualTo(Map.of("memberships", List.of("MEMBER"),
                "userRoles", List.of("MEMBER")));
        assertThat(detailStatus(s, slug, s.memberId)).isEqualTo(200);
    }

    // ------------------------------------------------------------------

    /** 公開スコープ（チームは PUBLIC・組織は PUBLIC）と、その ADMIN・DEPUTY_ADMIN・MEMBER・所属だけのサポーター。 */
    private record Scope(String type, Long id, String slug, Long adminId, Long deputyId, Long memberId,
                         Long supporterId) {
    }

    private Scope scope(String type) {
        boolean team = "TEAM".equals(type);
        Long id = team ? publicTeam("ロール変更-" + UUID.randomUUID()) : publicOrg("ロール変更-" + UUID.randomUUID());
        String slug = jdbc.queryForObject("SELECT slug FROM " + (team ? "teams" : "organizations") + " WHERE id = ?",
                String.class, id);
        ScopeType scopeType = team ? ScopeType.TEAM : ScopeType.ORGANIZATION;
        Long teamId = team ? id : null;
        Long orgId = team ? null : id;
        Long admin = fixtureUser("admin");
        Long deputy = fixtureUser("deputy");
        Long member = fixtureUser("member");
        Long supporter = fixtureUser("supporter");
        Long memberRoleId = roleId("MEMBER");
        inTx(() -> {
            MembershipTestHelper.insertMembership(em, admin, scopeType, id, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", teamId, orgId);
            MembershipTestHelper.insertMembership(em, deputy, scopeType, id, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, deputy, "DEPUTY_ADMIN", teamId, orgId);
            // MEMBER は招待参加と同じ形（在籍 MEMBER＋暫定の user_roles MEMBER 行。InviteRolePolicy）
            MembershipTestHelper.insertMembership(em, member, scopeType, id, RoleKind.MEMBER);
            // 招待参加・ロール変更が今も作る暫定の MEMBER 行（InviteRolePolicy・F01.2 03 手順 7）。テスト補助は所属ロールの行を
            // 拒否するので、RoleChangeMembershipKindIT と同じく role_id をバインドして作る
            em.createNativeQuery("INSERT INTO user_roles (user_id, role_id, team_id, organization_id, created_at, "
                            + "updated_at) VALUES (:u, :r, :t, :o, UTC_TIMESTAMP(), UTC_TIMESTAMP())")
                    .setParameter("u", member).setParameter("r", memberRoleId).setParameter("t", teamId)
                    .setParameter("o", orgId).executeUpdate();
            MembershipTestHelper.insertMembership(em, supporter, scopeType, id, RoleKind.SUPPORTER);
            return null;
        });
        generationScopes.add(new String[]{type, String.valueOf(id)});
        return new Scope(type, id, slug, admin, deputy, member, supporter);
    }

    private Long fixtureUser(String label) {
        Long id = viewer("role-change-" + label);
        fixtureUserIds.add(id);
        return id;
    }

    private String membersOnlyArticle(Scope s) {
        String slug = "rc-m-" + UUID.randomUUID().toString().substring(0, 12);
        Long id = inTx(() -> {
            BlogPostEntity.BlogPostEntityBuilder builder = BlogPostEntity.builder().authorId(s.adminId)
                    .title("1852 メンバー限定").slug(slug).body("本文").postType(PostType.BLOG)
                    .visibility(Visibility.MEMBERS_ONLY).status(PostStatus.PUBLISHED)
                    .publishedAt(LocalDateTime.now().minusDays(1));
            BlogPostEntity post = "TEAM".equals(s.type) ? builder.teamId(s.id).build()
                    : builder.organizationId(s.id).build();
            em.persist(post);
            em.flush();
            return post.getId();
        });
        articleIds.add(id);
        return slug;
    }

    private int detailStatus(Scope s, String slug, Long viewer) throws Exception {
        String param = "TEAM".equals(s.type) ? "teamId" : "organizationId";
        return http(get("/api/v1/blog/posts/" + slug).param(param, String.valueOf(s.id)), viewer)
                .andReturn().getResponse().getStatus();
    }

    private MockHttpServletResponse changeViaScopeApi(Scope s, Long target, String roleName, Long operator)
            throws Exception {
        String base = "TEAM".equals(s.type) ? "/api/v1/teams/" : "/api/v1/organizations/";
        return http(patch(base + s.slug + "/members/" + target + "/role")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"roleId\":" + roleId(roleName) + "}"), operator)
                .andReturn().getResponse();
    }

    private MockHttpServletResponse changeViaDashboard(Scope s, Long target, String roleName, Long operator)
            throws Exception {
        return http(patch("/api/v1/admin/dashboard/users/" + target + "/role")
                .param("scopeType", s.type).param("scopeId", String.valueOf(s.id))
                .param("roleId", String.valueOf(roleId(roleName))), operator)
                .andReturn().getResponse();
    }

    private long generation(Scope s) {
        return generationService.currentGeneration(s.type, s.id);
    }

    /** 対象者の当該スコープでの状態（在籍中の role_kind・user_roles のロール名）。 */
    private Map<String, List<String>> snapshot(Scope s, Long userId) {
        String column = "TEAM".equals(s.type) ? "team_id" : "organization_id";
        return Map.of(
                "memberships", jdbc.queryForList("SELECT role_kind FROM memberships WHERE user_id = ? AND scope_type = ? "
                        + "AND scope_id = ? AND left_at IS NULL ORDER BY id", String.class, userId, s.type, s.id),
                "userRoles", jdbc.queryForList("SELECT r.name FROM user_roles ur JOIN roles r ON r.id = ur.role_id "
                        + "WHERE ur.user_id = ? AND ur." + column + " = ? ORDER BY ur.id", String.class, userId, s.id));
    }

    private String code(MockHttpServletResponse res) throws Exception {
        JsonNode n = mapper.readTree(res.getContentAsString());
        return n.path("error").path("code").asText();
    }

    private Long roleId(String name) {
        return inTx(() -> {
            try {
                return ((Number) em.createNativeQuery("SELECT id FROM roles WHERE name = :n").setParameter("n", name)
                        .getSingleResult()).longValue();
            } catch (NoResultException e) {
                RoleSeedSupport.ensureCanonical(em, name);
                return ((Number) em.createNativeQuery("SELECT id FROM roles WHERE name = :n").setParameter("n", name)
                        .getSingleResult()).longValue();
            }
        });
    }
}
