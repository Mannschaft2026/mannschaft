package com.mannschaft.app.template;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.admin.entity.FeatureFlagEntity;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.entity.MembershipEntity;
import com.mannschaft.app.membership.repository.MembershipRepository;
import com.mannschaft.app.organization.repository.OrganizationRepository;
import com.mannschaft.app.role.entity.RoleEntity;
import com.mannschaft.app.role.entity.UserRoleEntity;
import com.mannschaft.app.role.repository.RoleRepository;
import com.mannschaft.app.role.repository.UserRoleRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.team.repository.TeamRepository;
import com.mannschaft.app.template.entity.ScopeFeatureDisplayPolicyEntity;
import com.mannschaft.app.template.repository.ScopeFeatureDisplayPolicyRepository;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.cache.CacheManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * 陣 A4-7 T4・S6（AC-9）: 閉鎖中の一般機能の表示設定。GET と PUT の成功応答に範囲外キーが無く、範囲外キーを含む PUT は
 * 403 で更新 0（SYSTEM_ADMIN にも効く）。開閉をまたぐ保存は 409。認可の拒否はこれらより先で、拒否時は DB 不変。
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("一般機能の表示設定の閉鎖（A4-7 T4 / S6）")
class ScopeFeatureDisplayClosureIT extends AbstractMySqlIntegrationTest {
    private static final String HEADER = "X-Extended-Scope-View";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private UserRepository users;
    @Autowired private TeamRepository teams;
    @Autowired private OrganizationRepository organizations;
    @Autowired private MembershipRepository memberships;
    @Autowired private RoleRepository roles;
    @Autowired private UserRoleRepository userRoles;
    @Autowired private ScopeFeatureDisplayPolicyRepository policies;
    @Autowired private FeatureFlagRepository featureFlags;
    @Autowired private CacheManager cacheManager;
    @Autowired private EntityManager entityManager;

    private Long admin;
    private Long member;
    private Long deputy;
    private Long outsider;
    private Long otherAdmin;
    private Long systemAdmin;
    private Long teamId;
    private Long orgId;
    private String teamPath;
    private String orgPath;

    @BeforeEach
    void fixture() {
        String[] names = {"SYSTEM_ADMIN", "ADMIN", "DEPUTY_ADMIN", "MEMBER", "SUPPORTER", "GUEST"};
        for (int i = 0; i < names.length; i++) {
            if (roles.findByName(names[i]).isEmpty()) {
                roles.saveAndFlush(RoleEntity.builder().name(names[i]).displayName(names[i])
                        .priority(i + 1).isSystem(true).build());
            }
        }
        admin = newUser();
        member = newUser();
        deputy = newUser();
        outsider = newUser();
        otherAdmin = newUser();
        systemAdmin = newUser();
        var team = teams.saveAndFlush(FeatureDisplayPolicyTestFixture.team());
        teamId = team.getId();
        var org = organizations.saveAndFlush(FeatureDisplayPolicyTestFixture.organization());
        orgId = org.getId();
        var otherTeam = teams.saveAndFlush(FeatureDisplayPolicyTestFixture.team());
        var otherOrg = organizations.saveAndFlush(FeatureDisplayPolicyTestFixture.organization());
        teamPath = "/api/v1/teams/" + team.getSlug() + "/feature-display-policies";
        orgPath = "/api/v1/organizations/" + org.getSlug() + "/feature-display-policies";
        for (ScopeType scope : List.of(ScopeType.TEAM, ScopeType.ORGANIZATION)) {
            Long id = scope == ScopeType.TEAM ? teamId : orgId;
            for (Long actor : List.of(admin, member, deputy)) {
                membership(actor, scope, id);
            }
            role(admin, scope, id, "ADMIN");
            role(deputy, scope, id, "DEPUTY_ADMIN");
            Long otherId = scope == ScopeType.TEAM ? otherTeam.getId() : otherOrg.getId();
            membership(otherAdmin, scope, otherId);
            role(otherAdmin, scope, otherId, "ADMIN");
        }
        role(systemAdmin, null, null, "SYSTEM_ADMIN");
        // 閉鎖前から保存されていた値（範囲外の files・範囲内の schedule）。
        for (boolean organization : new boolean[]{false, true}) {
            seed(organization, "files", false, false);
            seed(organization, "schedule", false, true);
        }
        entityManager.flush();
        entityManager.clear();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @ExtendedScopeClosed
    void 閉鎖中のGETは範囲外キーが0件で運営にも同じ(boolean organization) throws Exception {
        for (Long actor : List.of(admin, member, systemAdmin)) {
            MvcResult result = perform(get(path(organization)), actor);
            assertThat(result.getResponse().getStatus()).isEqualTo(200);
            assertThat(result.getResponse().getHeader(HEADER)).isEqualTo("CLOSED");
            assertInScopeOnly(result, organization);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 開放中は全キーを返し保存値がそのまま見える(boolean organization) throws Exception {
        MvcResult result = perform(get(path(organization)), member);
        assertThat(result.getResponse().getHeader(HEADER)).isEqualTo("OPEN");
        assertThat(keys(result)).containsExactlyElementsOf(FeatureDisplayCatalog.keys(scope(organization)));
        setOpen(false);
        assertInScopeOnly(perform(get(path(organization)), member), organization);
        setOpen(true);
        MvcResult reopened = perform(get(path(organization)), member);
        List<Boolean> files = JsonPath.read(reopened.getResponse().getContentAsString(),
                "$.data.features[?(@.featureKey == 'files')].memberVisible");
        assertThat(files).containsExactly(false);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @ExtendedScopeClosed
    void 閉鎖中の範囲内だけのPUTは成功し応答にも範囲外キーが無く保存値は残る(boolean organization) throws Exception {
        for (Long actor : List.of(admin, systemAdmin)) {
            MvcResult result = perform(putBody(organization, item("schedule", true, false)).header(HEADER, "CLOSED"), actor);
            assertThat(result.getResponse().getStatus()).isEqualTo(200);
            assertInScopeOnly(result, organization);
            MvcResult noHeader = perform(putBody(organization, item("schedule", true, false)), actor);
            assertThat(noHeader.getResponse().getStatus()).isEqualTo(200);
            assertInScopeOnly(noHeader, organization);
        }
        entityManager.flush();
        entityManager.clear();
        assertThat(rows(organization)).containsEntry("schedule", "true/false").containsEntry("files", "false/false");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @ExtendedScopeClosed
    void 閉鎖中の範囲外キーを含むPUTは運営でも403で1件も更新しない(boolean organization) throws Exception {
        Map<String, String> before = rows(organization);
        for (Long actor : List.of(admin, systemAdmin)) {
            for (String body : List.of(item("files", true, true),
                    item("schedule", true, false) + "," + item("billing", false, false))) {
                MvcResult result = perform(putBody(organization, body), actor);
                assertThat(result.getResponse().getStatus()).isEqualTo(403);
                assertThat(errorCode(result)).isEqualTo("FEATURE_GATE_001");
                assertThat(perform(putBody(organization, body).header(HEADER, "CLOSED"), actor)
                        .getResponse().getStatus()).isEqualTo(403);
            }
        }
        entityManager.flush();
        entityManager.clear();
        assertThat(rows(organization)).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @ExtendedScopeClosed
    void 認可の拒否は閉鎖と表示版より先で更新しない(boolean organization) throws Exception {
        Map<String, String> before = rows(organization);
        // 権限なし（在籍の一般・副管理者）と他テナント（部外者・別スコープの ADMIN）。
        for (Long actor : List.of(member, deputy, outsider, otherAdmin)) {
            for (String view : Arrays.asList(null, "OPEN", "broken")) {
                var request = putBody(organization, item("files", true, true) + "," + item("schedule", true, false));
                if (view != null) {
                    request.header(HEADER, view);
                }
                MvcResult result = perform(request, actor);
                assertThat(result.getResponse().getStatus()).isEqualTo(403);
                assertThat(errorCode(result)).isEqualTo("COMMON_002");
            }
        }
        for (Long actor : List.of(outsider, otherAdmin)) {
            MvcResult result = perform(get(path(organization)), actor);
            assertThat(result.getResponse().getStatus()).isEqualTo(403);
        }
        String missing = "/api/v1/" + (organization ? "organizations" : "teams") + "/does-not-exist/feature-display-policies";
        assertThat(perform(put(missing).contentType("application/json")
                .content("{\"features\":[" + item("files", true, true) + "]}"), systemAdmin)
                .getResponse().getStatus()).isEqualTo(404);
        entityManager.flush();
        entityManager.clear();
        assertThat(rows(organization)).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 開閉をまたぐ保存は409で更新しない(boolean organization) throws Exception {
        Map<String, String> before = rows(organization);
        // 開放で取得した全件を閉鎖後に送る: 版ありは 409、版なしは範囲外を含むので 403。
        String openData = perform(get(path(organization)), admin).getResponse().getContentAsString();
        String openBody = json.writeValueAsString(json.readTree(openData).get("data"));
        setOpen(false);
        MvcResult stale = perform(putRaw(organization, openBody).header(HEADER, "OPEN"), admin);
        assertThat(stale.getResponse().getStatus()).isEqualTo(409);
        assertThat(errorCode(stale)).isEqualTo("FEATURE_GATE_002");
        assertThat(perform(putRaw(organization, openBody), admin).getResponse().getStatus()).isEqualTo(403);

        // 閉鎖で取得した内容を開放後に送る: 版ありは 409。
        String closedData = perform(get(path(organization)), admin).getResponse().getContentAsString();
        String closedBody = json.writeValueAsString(json.readTree(closedData).get("data"));
        setOpen(true);
        MvcResult reverse = perform(putRaw(organization, closedBody).header(HEADER, "CLOSED"), admin);
        assertThat(reverse.getResponse().getStatus()).isEqualTo(409);
        assertThat(errorCode(reverse)).isEqualTo("FEATURE_GATE_002");

        entityManager.flush();
        entityManager.clear();
        assertThat(rows(organization)).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 不正な表示版は400で更新しない(boolean organization) throws Exception {
        Map<String, String> before = rows(organization);
        MvcResult result = perform(putBody(organization, item("schedule", true, false)).header(HEADER, "open"), admin);
        assertThat(result.getResponse().getStatus()).isEqualTo(400);
        assertThat(errorCode(result)).isEqualTo("FEATURE_GATE_003");
        entityManager.flush();
        entityManager.clear();
        assertThat(rows(organization)).isEqualTo(before);
    }

    // ── 補助 ──

    private Long newUser() {
        return users.saveAndFlush(FeatureDisplayPolicyTestFixture.user()).getId();
    }

    private void setOpen(boolean open) {
        FeatureFlagEntity flag = featureFlags.findByFlagKey(ExtendedScopeClosed.CLOSURE_KEY).orElseThrow();
        flag.updateFlag(open, null);
        featureFlags.saveAndFlush(flag);
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    private MvcResult perform(MockHttpServletRequestBuilder request, Long actor) throws Exception {
        return mvc.perform(request.with(user(actor.toString()))).andReturn();
    }

    private MockHttpServletRequestBuilder putBody(boolean organization, String items) {
        return putRaw(organization, "{\"features\":[" + items + "]}");
    }

    private MockHttpServletRequestBuilder putRaw(boolean organization, String body) {
        return put(path(organization)).contentType("application/json").content(body);
    }

    private static String item(String key, boolean memberVisible, boolean supporterVisible) {
        return "{\"featureKey\":\"" + key + "\",\"memberVisible\":" + memberVisible
                + ",\"supporterVisible\":" + supporterVisible + "}";
    }

    private static List<String> keys(MvcResult result) throws Exception {
        return JsonPath.read(result.getResponse().getContentAsString(), "$.data.features[*].featureKey");
    }

    private static String errorCode(MvcResult result) throws Exception {
        return JsonPath.read(result.getResponse().getContentAsString(), "$.error.code");
    }

    /** 範囲外キー（files・billing・market などの代表を明示）が無く、範囲内はカタログ順のまま全件ある。 */
    private void assertInScopeOnly(MvcResult result, boolean organization) throws Exception {
        assertThat(keys(result))
                .contains("schedule")
                .doesNotContain("files", "billing", "market", organization ? "translations" : "skills")
                .containsExactlyElementsOf(inScopeKeys(organization));
    }

    private List<String> inScopeKeys(boolean organization) {
        return FeatureDisplayCatalog.keys(scope(organization)).stream()
                .filter(key -> !FeatureDisplayCatalog.isExtendedScope(scope(organization), key))
                .collect(Collectors.toList());
    }

    private Map<String, String> rows(boolean organization) {
        return policies.findByScopeTypeAndScopeId(scope(organization), organization ? orgId : teamId).stream()
                .collect(Collectors.toMap(ScopeFeatureDisplayPolicyEntity::getFeatureKey,
                        row -> row.isMemberVisible() + "/" + row.isSupporterVisible(), (a, b) -> a, TreeMap::new));
    }

    private void seed(boolean organization, String key, boolean memberVisible, boolean supporterVisible) {
        policies.saveAndFlush(ScopeFeatureDisplayPolicyEntity.builder().scopeType(scope(organization))
                .scopeId(organization ? orgId : teamId).featureKey(key).memberVisible(memberVisible)
                .supporterVisible(supporterVisible).updatedBy(admin).build());
    }

    private String path(boolean organization) {
        return organization ? orgPath : teamPath;
    }

    private static FeatureDisplayScope scope(boolean organization) {
        return organization ? FeatureDisplayScope.ORGANIZATION : FeatureDisplayScope.TEAM;
    }

    private void membership(Long actor, ScopeType scope, Long id) {
        memberships.saveAndFlush(MembershipEntity.builder().userId(actor).scopeType(scope).scopeId(id)
                .roleKind(RoleKind.MEMBER).build());
    }

    private void role(Long actor, ScopeType scope, Long id, String name) {
        userRoles.saveAndFlush(UserRoleEntity.builder().userId(actor).roleId(roles.findByName(name).orElseThrow().getId())
                .teamId(scope == ScopeType.TEAM ? id : null).organizationId(scope == ScopeType.ORGANIZATION ? id : null)
                .grantedBy(actor).build());
    }
}
