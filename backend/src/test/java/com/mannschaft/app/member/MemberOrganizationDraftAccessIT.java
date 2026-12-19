package com.mannschaft.app.member;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.dashboard.MinRole;
import com.mannschaft.app.member.entity.MemberProfileEntity;
import com.mannschaft.app.member.entity.MemberSubtabRoleVisibilityEntity;
import com.mannschaft.app.member.entity.TeamPageEntity;
import com.mannschaft.app.member.entity.TeamPageSectionEntity;
import com.mannschaft.app.member.repository.MemberProfileRepository;
import com.mannschaft.app.member.repository.MemberSubtabRoleVisibilityRepository;
import com.mannschaft.app.member.repository.TeamPageRepository;
import com.mannschaft.app.member.repository.TeamPageSectionRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.role.dto.UserPermissionGroupAssignRequest;
import com.mannschaft.app.role.entity.PermissionEntity;
import com.mannschaft.app.role.entity.PermissionGroupEntity;
import com.mannschaft.app.role.entity.PermissionGroupPermissionEntity;
import com.mannschaft.app.role.entity.RolePermissionEntity;
import com.mannschaft.app.role.entity.UserPermissionGroupEntity;
import com.mannschaft.app.role.repository.PermissionGroupPermissionRepository;
import com.mannschaft.app.role.repository.PermissionGroupRepository;
import com.mannschaft.app.role.repository.PermissionRepository;
import com.mannschaft.app.role.repository.RolePermissionRepository;
import com.mannschaft.app.role.repository.RoleRepository;
import com.mannschaft.app.role.repository.UserPermissionGroupRepository;
import com.mannschaft.app.role.service.PermissionGroupService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-260926-0030: 組織の下書きは ADMIN と MANAGE_CONTENT を明示委任された副管理者だけが読める。
 *
 * <p>共通 MockMvc・実 MySQL・実認可を使い、V70.017 と同じ DEPUTY_ADMIN の既定付与を残す。
 * 既定付与を消すと、hasAdminOrPermissionInScope への置換でも誤って緑になるため、
 * 明示委任のない副管理者を拒否するアサーションを実装前の red とする。
 * TeamPageController#listPages / #getPage、TeamPageSectionController#listSections、
 * MemberProfileController#listMembers / #getMember / #lookupMembers / #copyMembers、
 * TeamPageController#changeStatus の HTTP 契約を固定する。</p>
 *
 * <p>フィクスチャだけを TransactionTemplate でコミットし、HTTP は実 Security と実認可を TX 外で通す。
 * 公式 PermissionGroupService の付与・撤回も個別にコミットし、次の要求への反映を検査する。
 * Writer の commit・rollback・並行変更は内部境界試験が担う。
 * Flyway 無効の共通構成では不足する権限カタログ・既定付与だけを所有管理して補い、
 * 実 migration 適用の証明とは区別する。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-260926-0030 組織下書きの明示委任と不在同値")
class MemberOrganizationDraftAccessIT extends AbstractMySqlIntegrationTest {
    private static final String PERMISSION = "MANAGE_CONTENT";
    private static final String ORGANIZATION = "ORGANIZATION";
    private static final String PAGES = "/api/v1/team/pages";
    private static final String MEMBERS = "/api/v1/team/members";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private UserRepository users;
    @Autowired private TeamPageRepository pages;
    @Autowired private TeamPageSectionRepository sections;
    @Autowired private MemberProfileRepository profiles;
    @Autowired private MemberSubtabRoleVisibilityRepository subtabs;
    @Autowired private PermissionRepository permissions;
    @Autowired private RoleRepository roles;
    @Autowired private RolePermissionRepository rolePermissions;
    @Autowired private PermissionGroupRepository groups;
    @Autowired private PermissionGroupPermissionRepository groupPermissions;
    @Autowired private UserPermissionGroupRepository assignments;
    @Autowired private PermissionGroupService permissionGroups;
    @Autowired private AccessControlService access;
    @PersistenceContext private EntityManager em;

    private Long org;
    private Long otherOrg;
    private Long admin;
    private Long delegated;
    private Long unassigned;
    private Long foreignPermission;
    private Long permittedMember;
    private Long outsider;
    private Long permissionId;
    private Long delegatedGroup;
    private Long createdPermission;
    private Long createdDefaultGrant;
    private final List<Long> createdUsers = new ArrayList<>();
    private TeamPageEntity draft;
    private TeamPageEntity published;
    private Long profile;
    private final String key = UUID.randomUUID().toString().substring(0, 8);

    enum ReadPath { PAGE, SECTIONS, PROFILES, PROFILE, LOOKUP }

    @BeforeEach
    void fixture() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> committedFixture());
    }

    private void committedFixture() {
        for (String role : List.of("ADMIN", "DEPUTY_ADMIN", "MEMBER", "SUPPORTER")) {
            RoleSeedSupport.ensureCanonical(em, role);
        }
        org = TeamOrgFixtureHelper.insertOrganization(em, "下書き試練", "draft-org-" + key);
        otherOrg = TeamOrgFixtureHelper.insertOrganization(em, "別組織", "draft-other-" + key);
        admin = actor("admin", "ADMIN", org);
        delegated = actor("delegated", "DEPUTY_ADMIN", org);
        unassigned = actor("unassigned", "DEPUTY_ADMIN", org);
        foreignPermission = actor("foreign", "DEPUTY_ADMIN", org);
        MembershipTestHelper.insertMembership(em, foreignPermission, ScopeType.ORGANIZATION, otherOrg, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, foreignPermission, "DEPUTY_ADMIN", null, otherOrg);
        permittedMember = actor("member", "MEMBER", org);
        outsider = saveUser("outsider");

        prepareDefaultPermissionControl();

        delegatedGroup = grant(delegated, org, PermissionGroupEntity.TargetRole.DEPUTY_ADMIN);
        grant(foreignPermission, otherOrg, PermissionGroupEntity.TargetRole.DEPUTY_ADMIN);
        grant(permittedMember, org, PermissionGroupEntity.TargetRole.MEMBER);
        subtabs.save(MemberSubtabRoleVisibilityEntity.builder()
                .scopeType(com.mannschaft.app.dashboard.ScopeType.ORGANIZATION).scopeId(org)
                .subtabKey(MemberSubtabKey.MEMBER_PROFILES.getDbValue()).minRole(MinRole.PUBLIC).updatedBy(admin).build());
        draft = page(PageStatus.DRAFT, 0);
        published = page(PageStatus.PUBLISHED, 1);
        sections.save(TeamPageSectionEntity.builder().teamPageId(draft.getId())
                .sectionType(SectionType.TEXT).content("下書き限定の本文").build());
        profile = profiles.save(MemberProfileEntity.builder().teamPageId(draft.getId())
                .displayName("下書き限定の紹介").memberNumber("DRAFT-42").bio("下書き限定の略歴").build()).getId();
        em.flush();
        em.clear();
    }

    /** 不在時だけ V70.017 相当を補い、既存カタログ・既定付与の異常を上書きしない。 */
    private void prepareDefaultPermissionControl() {
        PermissionEntity permission = permissions.findByNameIn(List.of(PERMISSION)).stream().findFirst().orElse(null);
        if (permission == null) {
            permission = permissions.save(PermissionEntity.builder().name(PERMISSION)
                    .displayName("コンテンツ管理").scope(PermissionEntity.Scope.TEAM).build());
            createdPermission = permission.getId();
        }
        assertThat(permission.getName()).isEqualTo(PERMISSION);
        assertThat(permission.getScope()).as("V70.017 のカタログ分類を変更しない").isEqualTo(PermissionEntity.Scope.TEAM);
        permissionId = permission.getId();
        Long deputyRoleId = roles.findByName("DEPUTY_ADMIN").orElseThrow().getId();
        RolePermissionEntity defaultGrant = rolePermissions.findByRoleId(deputyRoleId).stream()
                .filter(row -> permissionId.equals(row.getPermissionId())).findFirst().orElse(null);
        if (defaultGrant == null) {
            defaultGrant = rolePermissions.save(RolePermissionEntity.builder().roleId(deputyRoleId)
                    .permissionId(permissionId).isDefault(true).build());
            createdDefaultGrant = defaultGrant.getId();
        }
        assertThat(defaultGrant.getIsDefault()).as("V70.017 の既定付与を消して試験を緑にしない").isTrue();
    }

    @AfterEach
    void cleanFixture() {
        for (Long scope : new Long[] {org, otherOrg}) {
            if (scope == null) continue;
            jdbc.update("DELETE FROM member_profiles WHERE team_page_id IN "
                    + "(SELECT id FROM team_pages WHERE organization_id = ?)", scope);
            jdbc.update("DELETE FROM team_page_sections WHERE team_page_id IN "
                    + "(SELECT id FROM team_pages WHERE organization_id = ?)", scope);
            jdbc.update("DELETE FROM team_pages WHERE organization_id = ?", scope);
            jdbc.update("DELETE FROM member_subtab_role_visibility WHERE scope_type = 'ORGANIZATION' AND scope_id = ?", scope);
            jdbc.update("DELETE FROM user_permission_groups WHERE group_id IN "
                    + "(SELECT id FROM permission_groups WHERE organization_id = ?)", scope);
            jdbc.update("DELETE FROM permission_group_permissions WHERE group_id IN "
                    + "(SELECT id FROM permission_groups WHERE organization_id = ?)", scope);
            jdbc.update("DELETE FROM permission_groups WHERE organization_id = ?", scope);
            jdbc.update("DELETE FROM role_permission_cache_generations WHERE scope_type = 'ORGANIZATION' AND scope_id = ?", scope);
            jdbc.update("DELETE FROM audit_logs WHERE organization_id = ?", scope);
        }
        for (Long userId : createdUsers) {
            jdbc.update("DELETE FROM user_roles WHERE user_id = ?", userId);
            jdbc.update("DELETE FROM memberships WHERE user_id = ?", userId);
            jdbc.update("DELETE FROM users WHERE id = ?", userId);
        }
        for (Long scope : new Long[] {org, otherOrg}) {
            if (scope != null) jdbc.update("DELETE FROM organizations WHERE id = ?", scope);
        }
        if (createdDefaultGrant != null) jdbc.update("DELETE FROM role_permissions WHERE id = ?", createdDefaultGrant);
        if (createdPermission != null) jdbc.update("DELETE FROM permissions WHERE id = ?", createdPermission);
    }

    @ParameterizedTest
    @EnumSource(ReadPath.class)
    void 管理者と明示委任副管理者は下書きを読める(ReadPath path) throws Exception {
        assertThat(access.hasPermission(delegated, org, ORGANIZATION, PERMISSION)).isTrue();
        for (Long actor : List.of(admin, delegated)) {
            assertThat(call(actor, request(path, false)).getResponse().getStatus()).as(path + " actor=" + actor).isEqualTo(200);
        }
    }

    @ParameterizedTest
    @EnumSource(ReadPath.class)
    void 明示委任のない利用者は入力資源不在と同じ応答になる(ReadPath path) throws Exception {
        assertThat(access.hasPermission(unassigned, org, ORGANIZATION, PERMISSION)).isFalse();
        assertThat(access.hasAdminOrPermissionInScope(unassigned, org, ORGANIZATION, PERMISSION))
                .as("共通の既定付与経路への単純置換を検出する陽性対照").isTrue();
        assertThat(access.hasPermission(permittedMember, org, ORGANIZATION, PERMISSION)).isTrue();
        for (Long actor : List.of(unassigned, foreignPermission, permittedMember, outsider)) {
            MvcResult actual = call(actor, request(path, false));
            MvcResult missing = call(actor, request(path, true));
            assertThat(actual.getResponse().getStatus()).as(path + " actor=" + actor).isEqualTo(404);
            assertThat(error(actual)).as(path + " の入力資源の不在と同値").isEqualTo(error(missing));
        }
    }

    @Test
    void 一覧は下書き本文と件数を漏らさずページ境界も一致する() throws Exception {
        for (Long actor : List.of(unassigned, foreignPermission, permittedMember, outsider)) {
            JsonNode first = body(call(actor, list(0, 1)));
            assertThat(first.at("/data").size()).isEqualTo(1);
            assertThat(first.at("/data/0/id").asLong()).isEqualTo(published.getId());
            assertThat(first.at("/meta/total").asLong()).isEqualTo(1);
            assertThat(first.at("/meta/totalPages").asInt()).isEqualTo(1);
            JsonNode second = body(call(actor, list(1, 1)));
            assertThat(second.at("/data").size()).isZero();
            assertThat(second.at("/meta/total").asLong()).isEqualTo(1);
        }
        for (Long actor : List.of(admin, delegated)) {
            JsonNode result = body(call(actor, list(0, 20)));
            assertThat(result.at("/data").size()).isEqualTo(2);
            assertThat(result.at("/meta/total").asLong()).isEqualTo(2);
        }
    }

    @Test
    void 下書きだけの組織は空と件数ゼロになる() throws Exception {
        pages.deleteById(published.getId());
        JsonNode result = body(call(unassigned, list(0, 20)));
        assertThat(result.at("/data").size()).isZero();
        assertThat(result.at("/meta/total").asLong()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"DRAFT", "PUBLISHED"})
    void 無委任副管理者は状態変更で下書きを返却も公開化もできない(String next) throws Exception {
        MvcResult actual = call(unassigned, json(patch(PAGES + "/{id}/publish", draft.getId()), Map.of("status", next)));
        MvcResult missing = call(unassigned, json(patch(PAGES + "/{id}/publish", Long.MAX_VALUE), Map.of("status", next)));
        assertThat(actual.getResponse().getStatus()).isEqualTo(404);
        assertThat(error(actual)).isEqualTo(error(missing));
        assertThat(pages.findById(draft.getId()).orElseThrow().getStatus()).isEqualTo(PageStatus.DRAFT);
    }

    @Test
    void 無委任副管理者は下書きコピー元を公開済みの先へ持ち出せない() throws Exception {
        MvcResult result = call(unassigned, json(post(PAGES + "/{id}/copy-members", published.getId()),
                Map.of("sourcePageId", draft.getId())));
        assertThat(result.getResponse().getStatus()).isEqualTo(404);
        assertThat(body(result).at("/error/code").asText()).isEqualTo("MEMBER_001");
        assertThat(profiles.findByTeamPageIdOrderBySortOrder(published.getId(),
                PageRequest.of(0, 20)).getContent()).isEmpty();
    }

    @Test
    void 子ゼロ件の下書きでも検索とコピー元を拒否する() throws Exception {
        TeamPageEntity empty = page(PageStatus.DRAFT, 2);
        assertThat(call(unassigned, get(MEMBERS + "/lookup").param("teamPageId", empty.getId().toString())
                .param("q", "")).getResponse().getStatus()).isEqualTo(404);
        assertThat(call(unassigned, json(post(PAGES + "/{id}/copy-members", published.getId()),
                Map.of("sourcePageId", empty.getId()))).getResponse().getStatus()).isEqualTo(404);
    }

    @Test
    void 権限の撤回と再付与は次の要求から反映される() throws Exception {
        assertThat(call(delegated, request(ReadPath.PAGE, false)).getResponse().getStatus()).isEqualTo(200);
        long before = permissionGeneration();
        permissionGroups.assignUserPermissionGroups(delegated, org, ORGANIZATION,
                new UserPermissionGroupAssignRequest(List.of()), admin);
        long revoked = permissionGeneration();
        assertThat(revoked).as("公式サービスの撤回と世代更新がコミット済み").isGreaterThan(before);
        assertThat(call(delegated, request(ReadPath.PAGE, false)).getResponse().getStatus()).isEqualTo(404);
        assertThat(body(call(delegated, list(0, 20))).at("/meta/total").asLong()).isEqualTo(1);
        permissionGroups.assignUserPermissionGroups(delegated, org, ORGANIZATION,
                new UserPermissionGroupAssignRequest(List.of(delegatedGroup)), admin);
        assertThat(permissionGeneration()).as("再付与の世代更新も別要求から見える").isGreaterThan(revoked);
        assertThat(call(delegated, request(ReadPath.PAGE, false)).getResponse().getStatus()).isEqualTo(200);
        assertThat(body(call(delegated, list(0, 20))).at("/meta/total").asLong()).isEqualTo(2);
    }

    @Test
    void 公開済みと同一ページコピー拒否順は従来どおり() throws Exception {
        assertThat(call(unassigned, get(PAGES + "/{id}", published.getId())).getResponse().getStatus()).isEqualTo(200);
        MvcResult same = call(unassigned, json(post(PAGES + "/{id}/copy-members", draft.getId()),
                Map.of("sourcePageId", draft.getId())));
        assertThat(same.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(same).at("/error/code").asText()).isEqualTo("MEMBER_011");
    }

    private long permissionGeneration() {
        return jdbc.queryForObject("SELECT COALESCE(MAX(generation), 0) FROM role_permission_cache_generations "
                + "WHERE scope_type = 'ORGANIZATION' AND scope_id = ?", Long.class, org);
    }

    private MockHttpServletRequestBuilder request(ReadPath path, boolean missing) {
        long pageId = missing ? Long.MAX_VALUE : draft.getId();
        return switch (path) {
            case PAGE -> get(PAGES + "/{id}", pageId);
            case SECTIONS -> get(PAGES + "/{id}/sections", pageId);
            case PROFILES -> get(MEMBERS).param("teamPageId", String.valueOf(pageId));
            case PROFILE -> get(MEMBERS + "/{id}", missing ? Long.MAX_VALUE : profile);
            case LOOKUP -> get(MEMBERS + "/lookup").param("teamPageId", String.valueOf(pageId)).param("q", "DRAFT");
        };
    }

    private MockHttpServletRequestBuilder list(int page, int size) {
        return get(PAGES).param("organizationId", org.toString()).param("page", String.valueOf(page))
                .param("size", String.valueOf(size));
    }

    private MvcResult call(Long actor, MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.with(user(actor.toString()))).andReturn();
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, Map<String, ?> content)
            throws Exception {
        return request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(content));
    }

    private JsonNode body(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsString());
    }

    private JsonNode error(MvcResult result) throws Exception {
        return body(result).path("error");
    }

    private TeamPageEntity page(PageStatus status, int order) {
        return pages.saveAndFlush(TeamPageEntity.builder().organizationId(org).title("下書き試練 " + order)
                .slug("draft-" + key + "-" + order).pageType(PageType.YEARLY).status(status)
                .visibility(PageVisibility.PUBLIC).description("元の下書き本文").sortOrder(order).build());
    }

    private Long actor(String name, String role, Long scope) {
        Long id = saveUser(name);
        MembershipTestHelper.insertMembership(em, id, ScopeType.ORGANIZATION, scope, RoleKind.MEMBER);
        if (!"MEMBER".equals(role)) {
            MembershipTestHelper.insertUserRole(em, id, role, null, scope);
        }
        return id;
    }

    private Long saveUser(String name) {
        Long userId = users.save(UserEntity.builder().email("org-draft-" + name + "-" + key + "@example.com")
                .lastName("試練").firstName(name).displayName(name).isSearchable(true).locale("ja").timezone("Asia/Tokyo")
                .status(UserEntity.UserStatus.ACTIVE).build()).getId();
        createdUsers.add(userId);
        return userId;
    }

    private Long grant(Long actor, Long scope, PermissionGroupEntity.TargetRole targetRole) {
        PermissionGroupEntity group = groups.save(PermissionGroupEntity.builder().organizationId(scope)
                .targetRole(targetRole).name("org-draft-" + UUID.randomUUID()).build());
        groupPermissions.save(PermissionGroupPermissionEntity.builder().groupId(group.getId()).permissionId(permissionId).build());
        assignments.save(UserPermissionGroupEntity.builder().userId(actor).groupId(group.getId()).assignedBy(admin).build());
        return group.getId();
    }
}
