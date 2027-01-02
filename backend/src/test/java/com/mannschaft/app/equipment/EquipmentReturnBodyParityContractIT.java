package com.mannschaft.app.equipment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.equipment.entity.EquipmentAssignmentEntity;
import com.mannschaft.app.equipment.entity.EquipmentItemEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.team.entity.TeamEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-260821-1027 T3: 備品返却（PATCH /teams/{teamId}/equipment/{id}/return）の存在オラクル本文正規化（試練）。
 *
 * <p>path の備品に属さない貸出記録 ID（同TEAMの別備品・他TEAMの備品）を指定した応答と、不在の貸出記録 ID の
 * 応答が status・error.code・message まで完全一致することを契約とする。修正前は前者が
 * {@code EQUIPMENT_009}（備品のスコープが一致しません）、後者が {@code EQUIPMENT_002}（貸出記録が見つかりません）
 * で本文が割れており RED になる（ステータスはどちらも404で既に一致）。</p>
 *
 * <p>金型: {@link EquipmentTeamDetailHttpContractIT}（実JWT・実Securityフィルタ・共通MySQL）。
 * 組織経路（/organizations/{orgId}/equipment/{id}/return）も同じ書き込みサービスを通る。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-260821-1027 T3 備品返却の越境/不在 本文一致契約")
class EquipmentReturnBodyParityContractIT extends AbstractMySqlIntegrationTest {

    private static final long MISSING = Long.MAX_VALUE;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private AuthTokenService tokens;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private FeatureFlagRepository featureFlagRepository;
    @Autowired private CacheManager cacheManager;
    @PersistenceContext private EntityManager em;

    private long teamA;
    private long admin;
    private long teamMember;
    private long supporter;
    private long deputy;
    private long systemAdmin;
    private long item;
    private long otherItem;
    private long foreignItem;
    private long ownAssignment;
    private long orgA;
    private long orgAdmin;
    private long orgMember;
    private long orgItem;
    private long orgOtherItem;
    private long orgForeignItem;
    private long orgOwnAssignment;
    private long orgOtherItemAssignment;
    private long orgForeignAssignment;
    private long otherItemAssignment;
    private long foreignAssignment;

    @Autowired private PlatformTransactionManager transactionManager;
    private EquipmentCommittedTestScopes committedScopes;

    @AfterEach
    void 親の試験データを片付ける() {
        if (committedScopes != null) {
            committedScopes.rollbackChildrenAndDelete();
        }
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void fixtureを用意する() {
        committedScopes = new EquipmentCommittedTestScopes(transactionManager, em);
        SecurityContextHolder.clearContext();
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenReturn(null);
        when(redisTemplate.hasKey(anyString())).thenReturn(false);
        teamA = committedScopes.commit(EquipmentScopeType.TEAM, this::team);
        long teamB = committedScopes.commit(EquipmentScopeType.TEAM, this::team);
        orgA = committedScopes.commit(EquipmentScopeType.ORGANIZATION, this::organization);
        long orgB = committedScopes.commit(EquipmentScopeType.ORGANIZATION, this::organization);
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_FACILITY_ENABLED");
        admin = user();
        teamMember = user();
        supporter = user();
        deputy = user();
        systemAdmin = user();
        MembershipTestHelper.insertUserRole(em, systemAdmin, "SYSTEM_ADMIN", null, null);
        long foreignAdmin = user();
        MembershipTestHelper.insertMembership(em, admin, ScopeType.TEAM, teamA, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, admin, "ADMIN", teamA, null);
        MembershipTestHelper.insertMembership(em, teamMember, ScopeType.TEAM, teamA, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, supporter, ScopeType.TEAM, teamA, RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, deputy, ScopeType.TEAM, teamA, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, deputy, "DEPUTY_ADMIN", teamA, null);
        MembershipTestHelper.insertMembership(em, foreignAdmin, ScopeType.TEAM, teamB, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, foreignAdmin, "ADMIN", teamB, null);
        item = item(teamA);
        otherItem = item(teamA);
        foreignItem = item(teamB);
        ownAssignment = assignment(item, teamMember, admin);
        otherItemAssignment = assignment(otherItem, teamMember, admin);
        foreignAssignment = assignment(foreignItem, foreignAdmin, foreignAdmin);
        // 組織経路（閲覧ガード EquipmentAssignmentViewAccessGuard を通る HTTP 経路）の fixture。
        orgAdmin = user();
        orgMember = user();
        MembershipTestHelper.insertMembership(em, supporter, ScopeType.ORGANIZATION, orgA, RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, deputy, ScopeType.ORGANIZATION, orgA, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, deputy, "DEPUTY_ADMIN", null, orgA);
        long orgForeignAdmin = user();
        MembershipTestHelper.insertMembership(em, orgAdmin, ScopeType.ORGANIZATION, orgA, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, orgAdmin, "ADMIN", null, orgA);
        MembershipTestHelper.insertMembership(em, orgMember, ScopeType.ORGANIZATION, orgA, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, orgForeignAdmin, ScopeType.ORGANIZATION, orgB, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, orgForeignAdmin, "ADMIN", null, orgB);
        orgItem = orgItem(orgA);
        orgOtherItem = orgItem(orgA);
        orgForeignItem = orgItem(orgB);
        orgOwnAssignment = assignment(orgItem, orgMember, orgAdmin);
        orgOtherItemAssignment = assignment(orgOtherItem, orgMember, orgAdmin);
        orgForeignAssignment = assignment(orgForeignItem, orgForeignAdmin, orgForeignAdmin);
        em.flush();
        em.clear();
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM equipment_assignments WHERE id = ?", Long.class, MISSING))
                .isZero();
    }

    @Test
    @DisplayName("AC-1027-T3-1: 他備品（同TEAM・他TEAM）の貸出記録IDと不在IDで status・error.code・message が一致する")
    void AC_1027_T3_1_越境と不在の本文一致() throws Exception {
        String token = tokens.issueAccessToken(admin, List.of("USER"));
        MvcResult missing = returnCall(token, MISSING);
        assertThat(missing.getResponse().getStatus()).isEqualTo(404);
        List<String> diffs = new ArrayList<>();
        for (long assignment : List.of(otherItemAssignment, foreignAssignment)) {
            MvcResult existing = returnCall(token, assignment);
            if (existing.getResponse().getStatus() != missing.getResponse().getStatus()
                    || !body(existing).equals(body(missing))) {
                diffs.add("assignment=" + assignment + ": 越境=" + existing.getResponse().getStatus() + " " + body(existing)
                        + " 不在=" + missing.getResponse().getStatus() + " " + body(missing));
            }
        }
        assertThat(diffs).as("越境と不在で応答が割れている").isEmpty();
    }

    @Test
    @DisplayName("AC-1027-T3-2: 越境返却の後も貸出記録の返却状態・備品の貸出数は不変")
    void AC_1027_T3_2_越境返却はDB不変() throws Exception {
        String token = tokens.issueAccessToken(admin, List.of("USER"));
        Map<String, List<Map<String, Object>>> before = snapshot();
        returnCall(token, otherItemAssignment);
        returnCall(token, foreignAssignment);
        returnCall(token, MISSING);
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-1027-T3-3: 正当ADMINが自備品の貸出記録を返却すると200で返却済みになる")
    void AC_1027_T3_3_正常返却() throws Exception {
        MvcResult result = returnCall(tokens.issueAccessToken(admin, List.of("USER")), ownAssignment);
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .isEqualTo(200);
        em.flush();
        assertThat(jdbcTemplate.queryForObject("SELECT returned_at IS NOT NULL FROM equipment_assignments WHERE id = ?",
                Boolean.class, ownAssignment)).isTrue();
        assertThat(jdbcTemplate.queryForObject("SELECT returned_at IS NULL FROM equipment_assignments WHERE id = ?",
                Boolean.class, otherItemAssignment)).isTrue();
    }

    @Test
    @DisplayName("AC-1027-T3-4: 未認証は実在・越境・不在とも401でDB不変")
    void AC_1027_T3_4_未認証は401() throws Exception {
        Map<String, List<Map<String, Object>>> before = snapshot();
        for (long assignment : List.of(ownAssignment, otherItemAssignment, foreignAssignment, MISSING)) {
            assertThat(returnCall(null, assignment).getResponse().getStatus()).isEqualTo(401);
        }
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-1027-T3-5: 一括返却でも他備品の貸出記録IDは不在IDと完全一致し、DBは不変")
    void AC_1027_T3_5_一括返却の越境と不在の本文一致() throws Exception {
        String token = tokens.issueAccessToken(admin, List.of("USER"));
        Map<String, List<Map<String, Object>>> before = snapshot();
        List<String> diffs = new ArrayList<>();
        // 自備品の貸出IDとの混在を含め、他備品IDの位置を変えても不在IDと同じ応答になること。
        for (List<Long> foreign : List.of(List.of(otherItemAssignment), List.of(foreignAssignment),
                List.of(ownAssignment, otherItemAssignment), List.of(otherItemAssignment, ownAssignment))) {
            List<Long> absent = foreign.stream().map(id -> id == otherItemAssignment || id == foreignAssignment ? MISSING : id).toList();
            MvcResult missing = bulkCall(token, absent);
            MvcResult existing = bulkCall(token, foreign);
            assertThat(missing.getResponse().getStatus()).isEqualTo(404);
            if (existing.getResponse().getStatus() != missing.getResponse().getStatus()
                    || !body(existing).equals(body(missing))) {
                diffs.add(foreign + ": 越境=" + existing.getResponse().getStatus() + " " + body(existing)
                        + " 不在=" + missing.getResponse().getStatus() + " " + body(missing));
            }
        }
        assertThat(diffs).as("一括返却で越境と不在の応答が割れている").isEmpty();
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-1027-T3-6: 一括返却の正常系（自備品のみ）は200で返却済みになる")
    void AC_1027_T3_6_一括返却の正常系() throws Exception {
        MvcResult result = bulkCall(tokens.issueAccessToken(admin, List.of("USER")), List.of(ownAssignment));
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .isEqualTo(200);
        em.flush();
        assertThat(jdbcTemplate.queryForObject("SELECT returned_at IS NOT NULL FROM equipment_assignments WHERE id = ?",
                Boolean.class, ownAssignment)).isTrue();
    }

    @Test
    @DisplayName("AC-1027-T3-7: 組織備品の単件・一括返却も、他備品・他組織の貸出記録IDは不在IDと完全一致し、DBは不変")
    void AC_1027_T3_7_組織経路の越境と不在の本文一致() throws Exception {
        Map<String, List<Map<String, Object>>> before = orgSnapshot();
        List<String> diffs = new ArrayList<>();
        // 組織ADMIN（返却の権限者）と組織MEMBER（備品を閲覧できる非権限者）の双方で、閲覧ガードを通る経路を確認する。
        for (long actor : List.of(orgAdmin, orgMember)) {
            String token = tokens.issueAccessToken(actor, List.of("USER"));
            MvcResult missing = orgCall(token, "/return", Map.of("assignmentId", MISSING));
            MvcResult bulkMissing = orgCall(token, "/return-bulk", Map.of("assignmentIds", List.of(MISSING)));
            assertThat(missing.getResponse().getStatus()).isEqualTo(404);
            assertThat(body(missing).path("error").path("code").asText()).isEqualTo("EQUIPMENT_002");
            assertThat(body(bulkMissing)).isEqualTo(body(missing));
            for (long foreign : List.of(orgOtherItemAssignment, orgForeignAssignment)) {
                MvcResult single = orgCall(token, "/return", Map.of("assignmentId", foreign));
                MvcResult bulk = orgCall(token, "/return-bulk", Map.of("assignmentIds", List.of(orgOwnAssignment, foreign)));
                for (MvcResult existing : List.of(single, bulk)) {
                    if (existing.getResponse().getStatus() != missing.getResponse().getStatus()
                            || !body(existing).equals(body(missing))) {
                        diffs.add("actor=" + actor + " assignment=" + foreign + ": 越境="
                                + existing.getResponse().getStatus() + " " + body(existing));
                    }
                }
            }
        }
        assertThat(diffs).as("組織経路で越境と不在の応答が割れている").isEmpty();
        assertThat(orgSnapshot()).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-1027-T3-8: 組織ADMINの正当な返却（単件）は200で返却済みになる")
    void AC_1027_T3_8_組織経路の正常返却() throws Exception {
        MvcResult result = orgCall(tokens.issueAccessToken(orgAdmin, List.of("USER")), "/return",
                Map.of("assignmentId", orgOwnAssignment));
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .isEqualTo(200);
        em.flush();
        assertThat(jdbcTemplate.queryForObject("SELECT returned_at IS NOT NULL FROM equipment_assignments WHERE id = ?",
                Boolean.class, orgOwnAssignment)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("AC-0349-2・3: 正式メンバーへの貸出、本人返却、在庫反映と再返却の拒否")
    void AC_0349_本人の貸出返却(boolean organization) throws Exception {
        long itemId = organization ? orgItem : item;
        long member = organization ? orgMember : teamMember;
        MvcResult assigned = assignCall(organization, deputy, Map.of("assignedToUserId", member, "quantity", 4,
                "note", "貸".repeat(300), "expectedReturnAt", LocalDateTime.now().toLocalDate().plusDays(3).toString()));
        assertThat(assigned.getResponse().getStatus()).isEqualTo(201);
        long assignmentId = body(assigned).path("data").path("assignmentId").asLong();
        assertThat(assignmentId).isPositive();
        assertThat(stock(itemId)).isZero();

        MvcResult returned = singleReturn(organization, member, assignmentId);
        assertThat(returned.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(returned).path("data").path("availableQuantity").asInt()).isEqualTo(4);
        assertThat(stock(itemId)).isEqualTo(4);
        assertThat(jdbcTemplate.queryForObject("SELECT returned_by_user_id FROM equipment_assignments WHERE id = ?",
                Long.class, assignmentId)).isEqualTo(member);
        assertThat(singleReturn(organization, member, assignmentId).getResponse().getStatus()).isEqualTo(409);
        assertThat(stock(itemId)).isEqualTo(4);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("AC-0349-2: 所属外・SUPPORTER・値の不備・権限不足の貸出は在庫・履歴に書き込まない")
    void AC_0349_貸出拒否(boolean organization) throws Exception {
        long actor = organization ? orgAdmin : admin;
        long member = organization ? orgMember : teamMember;
        long outsider = organization ? teamMember : orgMember;
        Map<String, List<Map<String, Object>>> before = organization ? orgSnapshot() : snapshot();
        for (long target : List.of(outsider, supporter)) {
            MvcResult result = assignCall(organization, actor, Map.of("assignedToUserId", target, "quantity", 1));
            assertThat(result.getResponse().getStatus()).isEqualTo(422);
        }
        for (Map<String, ?> payload : List.of(
                Map.of("assignedToUserId", member),
                Map.of("assignedToUserId", member, "quantity", 0),
                Map.of("assignedToUserId", member, "quantity", -1),
                Map.of("assignedToUserId", member, "quantity", 1, "note", "貸".repeat(301)))) {
            assertThat(assignCall(organization, actor, payload).getResponse().getStatus()).isEqualTo(400);
        }
        var payload = Map.of("assignedToUserId", member, "quantity", 5);
        assertThat(assignCall(organization, actor, payload).getResponse().getStatus()).isEqualTo(409);
        assertThat(assignCall(organization, member, payload).getResponse().getStatus()).isEqualTo(403);
        assertThat(organization ? orgSnapshot() : snapshot()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("AC-0349-4: 他人の返却済みも403、他備品・不在は404")
    void AC_0349_返却認可と状態診断の順序(boolean organization) throws Exception {
        long member = organization ? orgMember : teamMember;
        long actor = organization ? orgAdmin : admin;
        long sameItem = organization ? orgOwnAssignment : ownAssignment;
        long otherEquipment = organization ? orgOtherItemAssignment : otherItemAssignment;
        long foreignMember = organization ? teamMember : orgMember;
        assertThat(singleReturn(organization, deputy, sameItem).getResponse().getStatus()).isEqualTo(200);
        long otherBorrowerAssignment = assignment(organization ? orgItem : item, actor, actor);
        assertThat(singleReturn(organization, actor, otherBorrowerAssignment).getResponse().getStatus()).isEqualTo(200);
        Map<String, List<Map<String, Object>>> before = organization ? orgSnapshot() : snapshot();

        MvcResult otherBorrower = singleReturn(organization, member, otherBorrowerAssignment);
        assertThat(otherBorrower.getResponse().getStatus()).isEqualTo(403);
        for (long unauthorized : List.of(foreignMember, supporter, systemAdmin)) {
            assertThat(singleReturn(organization, unauthorized, sameItem).getResponse().getStatus()).isEqualTo(403);
            assertThat(singleReturn(organization, unauthorized, MISSING).getResponse().getStatus()).isEqualTo(403);
        }
        assertThat(singleReturn(organization, member, MISSING).getResponse().getStatus()).isEqualTo(404);
        assertThat(singleReturn(organization, member, otherEquipment).getResponse().getStatus()).isEqualTo(404);
        jdbcTemplate.update("UPDATE memberships SET left_at = NOW() WHERE user_id = ? AND scope_type = ? AND scope_id = ?",
                member, organization ? "ORGANIZATION" : "TEAM", organization ? orgA : teamA);
        assertThat(singleReturn(organization, member, sameItem).getResponse().getStatus()).isEqualTo(403);
        assertThat(organization ? orgSnapshot() : snapshot()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("AC-0349-1: 管理者は全件、MEMBERは本人分のみページングされる")
    void AC_0349_履歴の絞り込みとページング(boolean organization) throws Exception {
        long itemId = organization ? orgItem : item;
        long member = organization ? orgMember : teamMember;
        long firstOwnAssignment = organization ? orgOwnAssignment : ownAssignment;
        long secondOwnAssignment = assignment(itemId, member, deputy);
        long otherBorrower = organization ? orgAdmin : admin;
        // 改修前にサポーターへ貸し出された記録があっても履歴には公開しない。
        assignment(itemId, supporter, deputy);
        long latestAssignment = assignment(itemId, otherBorrower, deputy);
        em.flush();
        em.clear();
        JsonNode fullHistory = history(organization, deputy, 0);
        assertThat(fullHistory.path("meta").path("total").asInt()).isEqualTo(4);
        assertThat(fullHistory.path("data").get(0).path("assignmentId").asLong()).isEqualTo(latestAssignment);
        JsonNode firstPage = history(organization, member, 0);
        JsonNode secondPage = history(organization, member, 1);
        assertThat(firstPage.path("meta").path("total").asInt()).isEqualTo(2);
        assertThat(firstPage.path("meta").path("totalPages").asInt()).isEqualTo(2);
        assertThat(firstPage.path("data").get(0).path("assignmentId").asLong()).isEqualTo(secondOwnAssignment);
        assertThat(secondPage.path("data").get(0).path("assignmentId").asLong()).isEqualTo(firstOwnAssignment);
        assertThat(history(organization, member, 2).path("data").isEmpty()).isTrue();
        JsonNode supporterHistory = history(organization, supporter, 0);
        assertThat(supporterHistory.path("meta").path("total").asInt()).isZero();
        assertThat(supporterHistory.path("data").isEmpty()).isTrue();
    }

    private String equipmentPath(boolean organization) {
        return organization ? "/api/v1/organizations/" + orgA + "/equipment/" + orgItem
                : "/api/v1/teams/" + teamA + "/equipment/" + item;
    }

    private MvcResult assignCall(boolean organization, long actor, Map<String, ?> payload) throws Exception {
        String url = equipmentPath(organization) + "/assign";
        return call(post(url).servletPath(url).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(payload)), actor);
    }

    private MvcResult singleReturn(boolean organization, long actor, long assignmentId) throws Exception {
        String url = equipmentPath(organization) + "/return";
        return call(patch(url).servletPath(url).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("assignmentId", assignmentId))), actor);
    }

    private JsonNode history(boolean organization, long actor, int page) throws Exception {
        String url = equipmentPath(organization) + "/history";
        MvcResult result = call(get(url).servletPath(url).param("page", String.valueOf(page)).param("size", "1"), actor);
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        return body(result);
    }

    private MvcResult call(MockHttpServletRequestBuilder request,
                           long actor) throws Exception {
        try {
            return mockMvc.perform(request.header("Authorization", "Bearer " + tokens.issueAccessToken(actor, List.of("USER"))))
                    .andReturn();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private int stock(long itemId) {
        em.flush();
        return jdbcTemplate.queryForObject("SELECT quantity - assigned_quantity FROM equipment_items WHERE id = ?",
                Integer.class, itemId);
    }

    private MvcResult orgCall(String token, String suffix, Map<String, ?> payload) throws Exception {
        String url = "/api/v1/organizations/" + orgA + "/equipment/" + orgItem + suffix;
        var request = patch(url).servletPath(url).header("Accept-Language", "ja")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(payload));
        if (token != null) request.header("Authorization", "Bearer " + token);
        try { return mockMvc.perform(request).andReturn(); }
        finally { SecurityContextHolder.clearContext(); }
    }

    private Map<String, List<Map<String, Object>>> orgSnapshot() {
        em.flush();
        em.clear();
        Map<String, List<Map<String, Object>>> rows = new LinkedHashMap<>();
        rows.put("items", ownedRows("SELECT * FROM equipment_items WHERE id IN (?, ?, ?) ORDER BY id",
                orgItem, orgOtherItem, orgForeignItem));
        rows.put("assignments", ownedRows("SELECT * FROM equipment_assignments WHERE equipment_item_id IN (?, ?, ?) ORDER BY id",
                orgItem, orgOtherItem, orgForeignItem));
        return rows;
    }

    private long organization() {
        OrganizationEntity org = OrganizationEntity.builder()
                .slug("eqret-" + UUID.randomUUID().toString().substring(0, 20)).name("備品返却試練組織")
                .orgType(OrganizationEntity.OrgType.ASSOCIATION)
                .visibility(OrganizationEntity.Visibility.PRIVATE)
                .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE)
                .supporterEnabled(false).build();
        em.persist(org);
        return org.getId();
    }

    private long orgItem(long orgId) {
        EquipmentItemEntity entity = EquipmentItemEntity.builder().organizationId(orgId).name("備品返却試練")
                .quantity(5).assignedQuantity(1).status(EquipmentStatus.AVAILABLE).isConsumable(false)
                .qrCode("eqret-" + UUID.randomUUID()).build();
        em.persist(entity);
        return entity.getId();
    }

    private MvcResult bulkCall(String token, List<Long> assignmentIds) throws Exception {
        String url = "/api/v1/teams/" + teamA + "/equipment/" + item + "/return-bulk";
        var request = patch(url).servletPath(url).header("Accept-Language", "ja")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("assignmentIds", assignmentIds)));
        if (token != null) request.header("Authorization", "Bearer " + token);
        try { return mockMvc.perform(request).andReturn(); }
        finally { SecurityContextHolder.clearContext(); }
    }

    private MvcResult returnCall(String token, long assignmentId) throws Exception {
        String url = "/api/v1/teams/" + teamA + "/equipment/" + item + "/return";
        var request = patch(url).servletPath(url).header("Accept-Language", "ja")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("assignmentId", assignmentId)));
        if (token != null) request.header("Authorization", "Bearer " + token);
        try { return mockMvc.perform(request).andReturn(); }
        finally { SecurityContextHolder.clearContext(); }
    }

    private JsonNode body(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private Map<String, List<Map<String, Object>>> snapshot() {
        em.flush();
        em.clear();
        Map<String, List<Map<String, Object>>> rows = new LinkedHashMap<>();
        rows.put("items", ownedRows("SELECT * FROM equipment_items WHERE id IN (?, ?, ?) ORDER BY id",
                item, otherItem, foreignItem));
        rows.put("assignments", ownedRows("SELECT * FROM equipment_assignments WHERE equipment_item_id IN (?, ?, ?) ORDER BY id",
                item, otherItem, foreignItem));
        return rows;
    }

    private List<Map<String, Object>> ownedRows(String sql, Object... args) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, args);
        rows.forEach(row -> row.replaceAll((column, value) -> value instanceof byte[] bytes
                ? Base64.getEncoder().encodeToString(bytes) : value));
        return rows;
    }

    private long user() {
        UserEntity user = UserEntity.builder().email("eqret-" + UUID.randomUUID() + "@example.com")
                .lastName("備品").firstName("返却").displayName("備品返却試練").status(UserEntity.UserStatus.ACTIVE)
                .isSearchable(false).locale("ja").timezone("Asia/Tokyo").build();
        em.persist(user);
        return user.getId();
    }

    private long team() {
        TeamEntity team = TeamEntity.builder().name("備品返却試練")
                .slug("eqret-" + UUID.randomUUID().toString().substring(0, 20))
                .visibility(TeamEntity.Visibility.PUBLIC).supporterEnabled(false).build();
        em.persist(team);
        return team.getId();
    }

    private long item(long teamId) {
        EquipmentItemEntity entity = EquipmentItemEntity.builder().teamId(teamId).name("備品返却試練")
                .quantity(5).assignedQuantity(1).status(EquipmentStatus.AVAILABLE).isConsumable(false)
                .qrCode("eqret-" + UUID.randomUUID()).build();
        em.persist(entity);
        return entity.getId();
    }

    private long assignment(long itemId, long to, long by) {
        EquipmentAssignmentEntity entity = EquipmentAssignmentEntity.builder().equipmentItemId(itemId)
                .assignedToUserId(to).assignedByUserId(by).quantity(1).assignedAt(LocalDateTime.now()).build();
        em.persist(entity);
        return entity.getId();
    }
}
