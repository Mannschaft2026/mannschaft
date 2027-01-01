package com.mannschaft.app.shiftbudget;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.budget.BudgetCategoryType;
import com.mannschaft.app.budget.BudgetFiscalYearStatus;
import com.mannschaft.app.budget.entity.BudgetCategoryEntity;
import com.mannschaft.app.budget.entity.BudgetConfigEntity;
import com.mannschaft.app.budget.entity.BudgetFiscalYearEntity;
import com.mannschaft.app.budget.repository.BudgetCategoryRepository;
import com.mannschaft.app.budget.repository.BudgetConfigRepository;
import com.mannschaft.app.budget.repository.BudgetFiscalYearRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.todo.ProjectStatus;
import com.mannschaft.app.todo.ProjectVisibility;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.entity.ProjectEntity;
import com.mannschaft.app.todo.repository.ProjectRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-260910-1601: 割当作成候補 GET の通常の機能・ロール契約を実 JWT・実認可・実 MySQL で固定する。
 * 外部 Redis だけを共通基底でモックし、業務 Bean は実物を使う。読み取り API のため fixture は
 * テスト TX 内で永続化し、各ケースの rollback で破棄する。共有キャッシュと可変設定は後始末する。
 *
 * <p>AC 対応: 作成者の候補取得→作成権限を持つ利用者は四種類の候補を取得できる、
 * 年度・費目→年度は期間状態を含み現在組織だけ／費目は選択年度の全階層と種別、
 * チーム→現在組織の加盟チームだけ、プロジェクト→既定は組織の進行中／選択チームだけ／
 * 閲覧不可のチームは空でも組織候補は維持／他状態も取得／二十一件目に到達、
 * 認可・失敗の区別→作成権限なし403／未認証401／機能無効503／空候補200／入力不足400、
 * 既存管理 API の権限維持→委譲された作成者でも既存管理GETは拒否。</p>
 * <p>未認証401・入力不足400・既存管理GETの403は既存契約の characterization、
 * 新しい候補GETの正常応答・権限判定・フラグ判定は未実装による red を確認する。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-260910-1601 割当作成候補の機能・権限契約")
class ShiftBudgetAllocationOptionsContractIT extends AbstractMySqlIntegrationTest {
    private static final String OPTIONS = "/api/v1/shift-budget/allocations/options";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private AuthTokenService tokens;
    @Autowired private UserRepository users;
    @Autowired private BudgetFiscalYearRepository years;
    @Autowired private BudgetCategoryRepository categories;
    @Autowired private BudgetConfigRepository configs;
    @Autowired private ProjectRepository projects;
    @Autowired private FeatureFlagRepository flags;
    @Autowired private CacheManager caches;
    @Autowired private ShiftBudgetProperties properties;
    @PersistenceContext private EntityManager em;

    private Long org;
    private Long otherOrg;
    private Long team;
    private Long secondTeam;
    private Long admin;
    private Long delegated;
    private Long viewer;
    private Long member;
    private Long foreignAdmin;
    private Long year;
    private Long otherYear;
    private Long foreignYear;
    private boolean oldEnabled;
    private int projectSequence;

    @BeforeEach
    void 準備() {
        projectSequence = 0;
        oldEnabled = properties.isEnabled();
        properties.setEnabled(true);
        clearCaches();
        FeatureFlagTestSupport.enable(flags, caches, "FEATURE_SHIFT_ENABLED");
        org = TeamOrgFixtureHelper.insertOrganization(em, "候補組織", slug());
        otherOrg = TeamOrgFixtureHelper.insertOrganization(em, "別組織", slug());
        team = TeamOrgFixtureHelper.insertTeam(em, "加盟チーム", slug());
        secondTeam = TeamOrgFixtureHelper.insertTeam(em, "第二加盟チーム", slug());
        affiliation(team, org, "ACTIVE");
        affiliation(secondTeam, org, "ACTIVE");
        admin = user("管理者");
        delegated = user("委譲された作成者");
        viewer = user("閲覧専用");
        member = user("通常メンバー");
        foreignAdmin = user("別組織管理者");
        for (Long actor : List.of(admin, delegated, viewer, member)) {
            MembershipTestHelper.insertMembership(em, actor, ScopeType.ORGANIZATION, org, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertMembership(em, foreignAdmin, ScopeType.ORGANIZATION, otherOrg, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, admin, "ADMIN", null, org);
        MembershipTestHelper.insertUserRole(em, foreignAdmin, "ADMIN", null, otherOrg);
        permission("BUDGET_ADMIN");
        permission("BUDGET_VIEW");
        em.createNativeQuery("INSERT INTO role_permissions (role_id, permission_id, is_default, created_at) "
                + "SELECT r.id, p.id, 1, NOW() FROM roles r CROSS JOIN permissions p "
                + "WHERE r.name = 'ADMIN' AND p.name = 'BUDGET_ADMIN' "
                + "AND NOT EXISTS (SELECT 1 FROM role_permissions rp WHERE rp.role_id = r.id AND rp.permission_id = p.id)")
                .executeUpdate();
        grant(delegated, "BUDGET_ADMIN");
        grant(viewer, "BUDGET_VIEW");
        year = fiscalYear(org, "今年度", BudgetFiscalYearStatus.OPEN);
        otherYear = fiscalYear(org, "締めた年度", BudgetFiscalYearStatus.CLOSED);
        foreignYear = fiscalYear(otherOrg, "別組織年度", BudgetFiscalYearStatus.OPEN);
        category(year, null, "費目", BudgetCategoryType.EXPENSE);
        project(TodoScopeType.ORGANIZATION, org, "組織プロジェクト", ProjectStatus.ACTIVE);
        em.flush();
    }

    @AfterEach
    void 共有設定とキャッシュを戻す() {
        properties.setEnabled(oldEnabled);
        clearCaches();
    }

    @ParameterizedTest
    @ValueSource(strings = {"fiscalYears", "categories", "teams", "projects"})
    void 作成権限を持つ利用者は四種類の候補を取得できる(String kind) throws Exception {
        for (Long actor : List.of(admin, delegated)) {
            http(request(kind), actor).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items").isArray())
                    .andExpect(jsonPath("$.data.items[0].id").isNumber())
                    .andExpect(jsonPath("$.data.items[0].name").isString())
                    .andExpect(jsonPath("$.data.total").isNumber());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"fiscalYears", "categories", "teams", "projects"})
    void 作成権限のない利用者には四種類とも拒否する(String kind) throws Exception {
        for (Long actor : List.of(viewer, member, foreignAdmin)) {
            http(request(kind), actor).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_BUDGET_027"));
        }
    }

    @Test
    void 非所属SYSTEM_ADMINは基本候補を読めるがプロジェクトは通常閲覧権限に従う() throws Exception {
        Long systemAdmin = user("組織外システム管理者");
        MembershipTestHelper.insertUserRole(em, systemAdmin, "SYSTEM_ADMIN", null, null);
        for (String kind : List.of("fiscalYears", "categories", "teams")) {
            assertThat(ids(data(request(kind), systemAdmin))).isNotEmpty();
        }
        project(TodoScopeType.TEAM, team, "非所属チーム候補", ProjectStatus.ACTIVE);
        JsonNode organization = data(request("projects"), systemAdmin);
        assertThat(ids(organization)).isEmpty();
        assertThat(organization.path("total").asLong()).isZero();
        JsonNode teamOptions = data(request("projects").param("projectScope", "team").param("teamId", team.toString()), systemAdmin);
        assertThat(ids(teamOptions)).isEmpty();
        assertThat(teamOptions.path("total").asLong()).isZero();
    }

    @Test
    void 削除済み親組織の候補は公開しない() throws Exception {
        em.find(OrganizationEntity.class, org).softDelete();
        em.flush();
        em.clear();

        for (String kind : List.of("fiscalYears", "categories", "teams", "projects")) {
            http(request(kind), delegated).andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("ORG_001"));
        }
    }

    @Test
    void 未認証は401() throws Exception {
        http(request("fiscalYears"), null).andExpect(status().isUnauthorized());
    }

    @Test
    void 委譲された作成者でも既存管理GETは拒否() throws Exception {
        http(get("/api/v1/organizations/{org}/budget/fiscal-years", org), delegated)
                .andExpect(status().isForbidden());
        http(get("/api/v1/budget/fiscal-years/{year}/categories", year), delegated)
                .andExpect(status().isForbidden());
        http(request("fiscalYears"), delegated).andExpect(status().isOk());
        http(request("categories"), delegated).andExpect(status().isOk());
    }

    @Test
    void 年度は期間状態を含み現在組織だけ() throws Exception {
        JsonNode data = data(request("fiscalYears"), delegated);
        assertThat(ids(data)).containsExactlyInAnyOrder(year, otherYear);
        assertThat(data.path("total").asLong()).isEqualTo(2);
        JsonNode open = item(data, year);
        assertThat(open.path("name").asText()).isEqualTo("今年度");
        assertThat(open.path("startDate").asText()).isEqualTo("2026-04-01");
        assertThat(open.path("endDate").asText()).isEqualTo("2027-03-31");
        assertThat(open.path("status").asText()).isEqualTo("OPEN");
        assertThat(item(data, otherYear).path("status").asText()).isEqualTo("CLOSED");
    }

    @Test
    void 費目は選択年度の全階層と種別() throws Exception {
        Long parent = category(year, null, "支出親", BudgetCategoryType.EXPENSE);
        Long child = category(year, parent, "消耗品費", BudgetCategoryType.EXPENSE);
        Long income = category(year, null, "収入", BudgetCategoryType.INCOME);
        Long other = category(otherYear, null, "別年度費目", BudgetCategoryType.EXPENSE);
        Long foreign = category(foreignYear, null, "別組織費目", BudgetCategoryType.EXPENSE);
        JsonNode data = data(request("categories"), delegated);
        assertThat(ids(data)).contains(parent, child, income).doesNotContain(other, foreign);
        assertThat(item(data, child).path("parentId").asLong()).isEqualTo(parent);
        assertThat(item(data, child).path("name").asText()).isEqualTo("消耗品費");
        assertThat(item(data, parent).path("categoryType").asText()).isEqualTo("EXPENSE");
        assertThat(item(data, income).path("categoryType").asText()).isEqualTo("INCOME");
        JsonNode changed = data(get(OPTIONS).header("X-Organization-Id", org).param("kind", "categories")
                .param("fiscalYearId", otherYear.toString()), delegated);
        assertThat(ids(changed)).containsExactly(other);
    }

    @Test
    void 別組織年度の費目は取得できない() throws Exception {
        http(get(OPTIONS).header("X-Organization-Id", org).param("kind", "categories")
                .param("fiscalYearId", foreignYear.toString()), delegated).andExpect(status().is4xxClientError());
    }

    @Test
    void 現在組織の加盟チームだけ() throws Exception {
        Long foreign = TeamOrgFixtureHelper.insertTeam(em, "他組織チーム", slug());
        affiliation(foreign, otherOrg, "ACTIVE");
        Long pending = TeamOrgFixtureHelper.insertTeam(em, "招待中チーム", slug());
        affiliation(pending, org, "PENDING");
        JsonNode data = data(request("teams"), delegated);
        assertThat(ids(data)).containsExactlyInAnyOrder(team, secondTeam);
        assertThat(item(data, team).path("name").asText()).isEqualTo("加盟チーム");
    }

    @Test
    void プロジェクトの既定は組織の進行中() throws Exception {
        project(TodoScopeType.ORGANIZATION, org, "完了", ProjectStatus.COMPLETED);
        project(TodoScopeType.ORGANIZATION, otherOrg, "別組織", ProjectStatus.ACTIVE);
        project(TodoScopeType.TEAM, team, "チーム", ProjectStatus.ACTIVE);
        JsonNode data = data(request("projects"), delegated);
        assertThat(data.path("total").asLong()).isEqualTo(1);
        assertThat(data.path("items").get(0).path("name").asText()).isEqualTo("組織プロジェクト");
        assertThat(data.path("items").get(0).path("status").asText()).isEqualTo("ACTIVE");
    }

    @Test
    void プロジェクトは選択チームだけ() throws Exception {
        MembershipTestHelper.insertMembership(em, delegated, ScopeType.TEAM, team, RoleKind.MEMBER);
        Long chosen = project(TodoScopeType.TEAM, team, "選択チーム", ProjectStatus.ACTIVE);
        project(TodoScopeType.TEAM, secondTeam, "他チーム", ProjectStatus.ACTIVE);
        JsonNode data = data(request("projects").param("projectScope", "team").param("teamId", team.toString()), delegated);
        assertThat(ids(data)).containsExactly(chosen);
    }

    /** CMP-261230-1946: 候補に出すのは「見る」ができるプロジェクトだけ。サポーターには公開のものだけを出し、件数にも含めない。 */
    @Test
    void サポーターのチームは公開のプロジェクトだけを候補に出す() throws Exception {
        MembershipTestHelper.insertMembership(em, delegated, ScopeType.TEAM, team, RoleKind.SUPPORTER);
        em.createNativeQuery("UPDATE teams SET visibility = 'PUBLIC', supporter_enabled = 1 WHERE id = :id")
                .setParameter("id", team).executeUpdate();
        project(TodoScopeType.TEAM, team, "メンバーのみ", ProjectStatus.ACTIVE);
        Long open = projects.saveAndFlush(ProjectEntity.builder().scopeType(TodoScopeType.TEAM).scopeId(team)
                .title("公開").status(ProjectStatus.ACTIVE).visibility(ProjectVisibility.PUBLIC).createdBy(admin)
                .build()).getId();
        JsonNode data = data(request("projects").param("projectScope", "team").param("teamId", team.toString()), delegated);
        assertThat(ids(data)).containsExactly(open);
        assertThat(data.path("total").asLong()).isEqualTo(1);
        assertThat(data.path("items").get(0).path("name").asText()).isEqualTo("公開");
    }

    /**
     * CMP-261230-1946: 組織側も同じ。サポーターには委譲された予算の権限が効かず、候補の入口で断られる。入口を通れる
     * サポーターは、サポーターとして在籍する SYSTEM_ADMIN だけで、公開のものだけを出し、件数にも含めない。
     */
    @Test
    void サポーターの組織は公開のプロジェクトだけを候補に出す() throws Exception {
        em.createNativeQuery("UPDATE memberships SET role_kind = 'SUPPORTER' WHERE user_id = :u "
                        + "AND scope_type = 'ORGANIZATION' AND scope_id = :o")
                .setParameter("u", delegated).setParameter("o", org).executeUpdate();
        em.clear();
        http(request("projects"), delegated).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("SHIFT_BUDGET_027"));
        Long systemAdmin = user("組織のサポーターでもあるシステム管理者");
        MembershipTestHelper.insertUserRole(em, systemAdmin, "SYSTEM_ADMIN", null, null);
        MembershipTestHelper.insertMembership(em, systemAdmin, ScopeType.ORGANIZATION, org, RoleKind.SUPPORTER);
        Long open = projects.saveAndFlush(ProjectEntity.builder().scopeType(TodoScopeType.ORGANIZATION).scopeId(org)
                .title("公開").status(ProjectStatus.ACTIVE).visibility(ProjectVisibility.PUBLIC).createdBy(admin)
                .build()).getId();
        JsonNode data = data(request("projects"), systemAdmin);
        assertThat(ids(data)).containsExactly(open);
        assertThat(data.path("total").asLong()).isEqualTo(1);
        assertThat(ids(data(request("projects"), admin))).as("正式メンバーには両方").hasSize(2).contains(open);
    }

    @Test
    void 閲覧不可のチームは空でも組織候補は維持() throws Exception {
        project(TodoScopeType.TEAM, team, "非所属チーム", ProjectStatus.ACTIVE);
        JsonNode unavailable = data(request("projects").param("projectScope", "team").param("teamId", team.toString()), delegated);
        assertThat(ids(unavailable)).isEmpty();
        assertThat(unavailable.path("total").asLong()).isZero();
        JsonNode organization = data(request("projects").param("projectScope", "organization"), delegated);
        assertThat(organization.path("items").get(0).path("name").asText()).isEqualTo("組織プロジェクト");
    }

    @ParameterizedTest
    @ValueSource(strings = {"COMPLETED", "ARCHIVED"})
    void プロジェクトの他状態も取得できる(String state) throws Exception {
        Long id = project(TodoScopeType.ORGANIZATION, org, "他状態", ProjectStatus.valueOf(state));
        JsonNode data = data(request("projects").param("status", state), delegated);
        assertThat(ids(data)).containsExactly(id);
        assertThat(item(data, id).path("status").asText()).isEqualTo(state);
    }

    @Test
    void 二十一件目にページ送りで到達する() throws Exception {
        for (int i = 0; i < 20; i++) {
            project(TodoScopeType.ORGANIZATION, org, "候補" + i, ProjectStatus.ACTIVE);
        }
        JsonNode first = data(request("projects"), delegated);
        JsonNode second = data(request("projects").param("page", "1").param("size", "20"), delegated);
        assertThat(ids(first)).hasSize(20);
        assertThat(ids(second)).hasSize(1).doesNotContainAnyElementsOf(ids(first));
        assertThat(first.path("total").asLong()).isEqualTo(21);
        assertThat(second.path("total").asLong()).isEqualTo(21);
    }

    @Test
    void 空候補は正常な200() throws Exception {
        JsonNode data = data(get(OPTIONS).header("X-Organization-Id", org).param("kind", "categories")
                .param("fiscalYearId", otherYear.toString()), delegated);
        assertThat(ids(data)).isEmpty();
        assertThat(data.path("total").asLong()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"fiscalYears", "categories", "teams", "projects"})
    void 組織機能無効は503(String kind) throws Exception {
        configs.saveAndFlush(BudgetConfigEntity.builder().scopeType("ORGANIZATION").scopeId(org)
                .shiftBudgetEnabled(false).build());
        http(request(kind), delegated).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("SHIFT_BUDGET_001"));
    }

    @Test
    void グローバル機能無効は503() throws Exception {
        properties.setEnabled(false);
        http(request("fiscalYears"), delegated).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("SHIFT_BUDGET_001"));
    }

    @Test
    void 候補種類と必須パラメータの不足は400() throws Exception {
        for (MockHttpServletRequestBuilder request : List.of(get(OPTIONS), get(OPTIONS).param("kind", "unknown"),
                get(OPTIONS).param("kind", "categories"),
                get(OPTIONS).param("kind", "projects").param("projectScope", "team"))) {
            http(request.header("X-Organization-Id", org), delegated).andExpect(status().isBadRequest());
        }
    }

    private MockHttpServletRequestBuilder request(String kind) {
        MockHttpServletRequestBuilder request = get(OPTIONS).header("X-Organization-Id", org).param("kind", kind);
        if ("categories".equals(kind)) {
            request.param("fiscalYearId", year.toString());
        }
        return request;
    }

    private ResultActions http(MockHttpServletRequestBuilder request, Long actor) throws Exception {
        if (actor != null) {
            request.header("Authorization", "Bearer " + tokens.issueAccessToken(actor, List.of("MEMBER")));
        }
        return mvc.perform(request);
    }

    private JsonNode data(MockHttpServletRequestBuilder request, Long actor) throws Exception {
        String json = http(request, actor).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items").isArray()).andExpect(jsonPath("$.data.total").isNumber())
                .andReturn().getResponse().getContentAsString();
        return mapper.readTree(json).path("data");
    }

    private List<Long> ids(JsonNode data) {
        List<Long> ids = new ArrayList<>();
        data.path("items").forEach(item -> ids.add(item.path("id").asLong()));
        return ids;
    }

    private JsonNode item(JsonNode data, Long id) {
        for (JsonNode item : data.path("items")) {
            if (item.path("id").asLong() == id) {
                return item;
            }
        }
        throw new AssertionError("候補に ID " + id + " がない: " + data);
    }

    private Long user(String label) {
        return users.save(UserEntity.builder().email(slug() + "@example.com").lastName("候補試練")
                .firstName(label).displayName(label).status(UserEntity.UserStatus.ACTIVE)
                .locale("ja").timezone("Asia/Tokyo").isSearchable(false).build()).getId();
    }

    private Long fiscalYear(Long scope, String name, BudgetFiscalYearStatus state) {
        return years.save(BudgetFiscalYearEntity.builder().scopeType("ORGANIZATION").scopeId(scope).name(name)
                .startDate(LocalDate.of(2026, 4, 1)).endDate(LocalDate.of(2027, 3, 31))
                .status(state).createdBy(admin).build()).getId();
    }

    private Long category(Long fiscalYear, Long parent, String name, BudgetCategoryType type) {
        return categories.saveAndFlush(BudgetCategoryEntity.builder().fiscalYearId(fiscalYear).parentId(parent)
                .name(name).categoryType(type).build()).getId();
    }

    private Long project(TodoScopeType scope, Long scopeId, String title, ProjectStatus state) {
        return projects.saveAndFlush(ProjectEntity.builder().scopeType(scope).scopeId(scopeId).title(title)
                .status(state).visibility(ProjectVisibility.MEMBERS_ONLY).createdBy(admin)
                .dueDate(LocalDate.of(2027, 1, 1).plusDays(projectSequence++)).build()).getId();
    }

    private void affiliation(Long child, Long parent, String state) {
        TeamOrgFixtureHelper.insertTeamOrgMembership(em, child, parent, state, LocalDateTime.of(2026, 1, 1, 0, 0));
    }

    private void permission(String name) {
        em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                + "SELECT :name, :name, 'ORGANIZATION', NOW(), NOW() FROM DUAL "
                + "WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = :name)")
                .setParameter("name", name).executeUpdate();
    }

    private void grant(Long actor, String permission) {
        String name = slug();
        em.createNativeQuery("INSERT INTO permission_groups (organization_id, target_role, name, created_at, updated_at) "
                + "VALUES (:org, 'MEMBER', :name, NOW(), NOW())").setParameter("org", org).setParameter("name", name).executeUpdate();
        Long group = ((Number) em.createNativeQuery("SELECT id FROM permission_groups WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
        em.createNativeQuery("INSERT INTO permission_group_permissions (group_id, permission_id, created_at) "
                + "SELECT :group, id, NOW() FROM permissions WHERE name = :permission")
                .setParameter("group", group).setParameter("permission", permission).executeUpdate();
        em.createNativeQuery("INSERT INTO user_permission_groups (user_id, group_id, created_at) VALUES (:actor, :group, NOW())")
                .setParameter("actor", actor).setParameter("group", group).executeUpdate();
    }

    private void clearCaches() {
        for (String name : caches.getCacheNames()) {
            var cache = caches.getCache(name);
            if (cache != null) {
                cache.clear();
            }
        }
    }

    private String slug() {
        return "opt-" + UUID.randomUUID().toString().substring(0, 20);
    }
}
