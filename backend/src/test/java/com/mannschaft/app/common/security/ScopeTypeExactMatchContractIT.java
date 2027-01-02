package com.mannschaft.app.common.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.membership.CardStatus;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.entity.MemberCardEntity;
import com.mannschaft.app.membership.repository.MemberCardRepository;
import com.mannschaft.app.membership.service.QrTokenService;
import com.mannschaft.app.signage.service.SignageScreenService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.team.entity.TeamOrgMembershipEntity;
import com.mannschaft.app.team.repository.TeamOrgMembershipRepository;
import com.mannschaft.app.template.entity.ModuleDefinitionEntity;
import com.mannschaft.app.template.entity.TeamEnabledModuleEntity;
import com.mannschaft.app.template.repository.ModuleDefinitionRepository;
import com.mannschaft.app.template.repository.TeamEnabledModuleRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * スコープ種別の検査の契約テスト（CMP-261230-0814）。
 *
 * <p>共通判定（{@link AccessControlService}）は種別が {@code TEAM} / {@code ORGANIZATION} の完全一致のときだけ役割を返し、
 * 種別を文字列で受け取る入口（サイネージ・修繕計画 CSV・領収書の発行者設定・募集のペナルティと無断欠席・会員証の QR 認証）は
 * 対象外の種別を権限の確認より前に拒否する。チームと組織の番号が同じ状態を実 MySQL に作り、
 * 種別の取り違えが起きないことを HTTP の応答と DB の行数で確かめる。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("スコープ種別の検査の契約テスト（CMP-261230-0814）")
class ScopeTypeExactMatchContractIT extends AbstractMySqlIntegrationTest {

    private static final String C001 = CommonErrorCode.COMMON_001.getCode();
    private static final String C002 = CommonErrorCode.COMMON_002.getCode();

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private AccessControlService accessControlService;
    @Autowired private SignageScreenService signageScreenService;
    @PersistenceContext private EntityManager em;

    /** チームと組織で同じ番号。 */
    private Long sharedId;
    private Long teamAdminId;
    private Long orgAdminId;
    private Long memberId;
    private Long outsiderId;
    private Long systemAdminId;

    @BeforeEach
    void setUp() {
        sharedId = ((Number) em.createNativeQuery("SELECT GREATEST((SELECT COALESCE(MAX(id), 0) FROM teams), "
                + "(SELECT COALESCE(MAX(id), 0) FROM organizations)) + 1").getSingleResult()).longValue();
        em.createNativeQuery("INSERT INTO teams (id, name, template, visibility, supporter_enabled, version, member_count, "
                        + "slug, created_at, updated_at) VALUES (:id, '種別検査チーム', 'apartment', 'PUBLIC', 1, 0, 0, "
                        + "CONCAT('scope-type-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("id", sharedId).executeUpdate();
        em.createNativeQuery("INSERT INTO organizations (id, name, slug, org_type, visibility, hierarchy_visibility, "
                        + "supporter_enabled, version, created_at, updated_at) VALUES (:id, '種別検査組織', "
                        + "CONCAT('scope-type-', LEFT(REPLACE(UUID(),'-',''),8)), 'OTHER', 'PUBLIC', 'NONE', 1, 0, NOW(), NOW())")
                .setParameter("id", sharedId).executeUpdate();

        teamAdminId = insertUser("scope-type-team-admin@example.com");
        orgAdminId = insertUser("scope-type-org-admin@example.com");
        memberId = insertUser("scope-type-member@example.com");
        outsiderId = insertUser("scope-type-outsider@example.com");
        systemAdminId = insertUser("scope-type-sysadmin@example.com");

        MembershipTestHelper.insertUserRole(em, teamAdminId, "ADMIN", sharedId, null);
        MembershipTestHelper.insertMembership(em, teamAdminId, ScopeType.TEAM, sharedId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, orgAdminId, "ADMIN", null, sharedId);
        MembershipTestHelper.insertMembership(em, orgAdminId, ScopeType.ORGANIZATION, sharedId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, memberId, ScopeType.TEAM, sharedId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, memberId, ScopeType.ORGANIZATION, sharedId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);
        flushAndClear();
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    // ───────────────────────────── 共通判定 ─────────────────────────────

    @Nested
    @DisplayName("AC1: 共通判定")
    class CommonDecision {

        @ParameterizedTest
        @NullSource
        @ValueSource(strings = {"team", "Team", "organization", "Organization", "UNKNOWN", "PLATFORM", "GLOBAL", "PERSONAL"})
        @DisplayName("対象外の種別は、同じ番号のチーム・組織どちらの管理者でも役割なし")
        void 対象外の種別は役割なし(String scopeType) {
            for (Long actor : List.of(teamAdminId, orgAdminId, systemAdminId)) {
                assertNoRole(actor, sharedId, scopeType);
            }
            assertThat(accessControlService.resolveEffectiveRoleNames(
                    List.of(teamAdminId, orgAdminId, memberId), sharedId, scopeType)).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {"TEAM", "ORGANIZATION"})
        @DisplayName("スコープ ID が null なら役割なし")
        void スコープIDがnullなら役割なし(String scopeType) {
            for (Long actor : List.of(teamAdminId, orgAdminId, systemAdminId)) {
                assertNoRole(actor, null, scopeType);
            }
        }

        @Test
        @DisplayName("正しい種別では、その種別の管理者だけが通る")
        void 正しい種別は従来どおり() {
            assertThat(accessControlService.isAdmin(teamAdminId, sharedId, "TEAM")).isTrue();
            assertThat(accessControlService.isAdmin(orgAdminId, sharedId, "ORGANIZATION")).isTrue();
            assertNoRole(teamAdminId, sharedId, "ORGANIZATION");
            assertNoRole(orgAdminId, sharedId, "TEAM");
            assertThat(accessControlService.resolveEffectiveRoleNames(
                    List.of(teamAdminId, orgAdminId, memberId), sharedId, "TEAM"))
                    .containsOnly(Map.entry(teamAdminId, "ADMIN"), Map.entry(memberId, "MEMBER"));
            assertThat(accessControlService.resolveEffectiveRoleNames(
                    List.of(teamAdminId, orgAdminId, memberId), sharedId, "ORGANIZATION"))
                    .containsOnly(Map.entry(orgAdminId, "ADMIN"), Map.entry(memberId, "MEMBER"));
        }

        private void assertNoRole(Long actor, Long scopeId, String scopeType) {
            assertThat(accessControlService.isAdmin(actor, scopeId, scopeType)).isFalse();
            assertThat(accessControlService.isAdminOrAbove(actor, scopeId, scopeType)).isFalse();
            assertThat(accessControlService.canActAsScopeAdminOnly(actor, scopeId, scopeType)).isFalse();
            assertThatThrownBy(() -> accessControlService.checkAdminOrAbove(actor, scopeId, scopeType))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode").isEqualTo(CommonErrorCode.COMMON_002);
        }
    }

    // ───────────────────────────── サイネージ ─────────────────────────────

    @Nested
    @DisplayName("AC2: サイネージの画面の作成と一覧")
    class Signage {

        private static final String PATH = "/api/v1/signage/screens";

        @ParameterizedTest
        @NullSource
        @ValueSource(strings = {"team", "Team", "organization", "UNKNOWN", "PLATFORM", "GLOBAL", "PERSONAL", ""})
        @DisplayName("対象外の種別の作成は、管理者でも部外者でも 400 COMMON_001 で行が増えない")
        void 対象外の種別の作成は400(String scopeType) throws Exception {
            for (Long actor : List.of(orgAdminId, teamAdminId, outsiderId)) {
                assertError(create(actor, scopeType, sharedId), 400, C001);
            }
            assertThat(screenCount()).isZero();
        }

        @ParameterizedTest
        @ValueSource(strings = {"TEAM", "ORGANIZATION"})
        @DisplayName("スコープ ID の無い作成は 400 COMMON_001 で行が増えない")
        void スコープIDの無い作成は400(String scopeType) throws Exception {
            long before = count("SELECT COUNT(*) FROM signage_screens");
            for (Long actor : List.of(orgAdminId, teamAdminId, systemAdminId)) {
                assertError(create(actor, scopeType, null), 400, C001);
            }
            assertThat(count("SELECT COUNT(*) FROM signage_screens")).isEqualTo(before);
        }

        @ParameterizedTest
        @ValueSource(strings = {"team", "organization", "UNKNOWN", "PLATFORM"})
        @DisplayName("対象外の種別の一覧は、権限の有無によらず 400 COMMON_001")
        void 対象外の種別の一覧は400(String scopeType) throws Exception {
            for (Long actor : List.of(orgAdminId, teamAdminId, outsiderId)) {
                assertError(call(actor, get(PATH).param("scopeType", scopeType)
                        .param("scopeId", sharedId.toString())), 400, C001);
            }
        }

        @Test
        @DisplayName("種別が null の一覧は COMMON_001")
        void 種別がnullの一覧はCOMMON_001() {
            assertThatThrownBy(() -> signageScreenService.listScreensForActor(null, sharedId, orgAdminId))
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode").isEqualTo(CommonErrorCode.COMMON_001);
        }

        @Test
        @DisplayName("正しい種別は従来どおり: その種別の管理者は 201、もう一方の管理者は 403")
        void 正しい種別は従来どおり() throws Exception {
            assertThat(create(teamAdminId, "TEAM", sharedId).getStatus()).isEqualTo(201);
            assertThat(create(orgAdminId, "ORGANIZATION", sharedId).getStatus()).isEqualTo(201);
            assertError(create(orgAdminId, "TEAM", sharedId), 403, C002);
            assertError(create(teamAdminId, "ORGANIZATION", sharedId), 403, C002);
            assertThat(screenCount()).isEqualTo(2);
            assertThat(call(teamAdminId, get(PATH).param("scopeType", "TEAM")
                    .param("scopeId", sharedId.toString())).getStatus()).isEqualTo(200);
            assertThat(call(orgAdminId, get(PATH).param("scopeType", "ORGANIZATION")
                    .param("scopeId", sharedId.toString())).getStatus()).isEqualTo(200);
        }

        private MockHttpServletResponse create(Long actor, String scopeType, Long scopeId) throws Exception {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("scopeType", scopeType);
            body.put("scopeId", scopeId);
            body.put("name", "種別検査の画面");
            return call(actor, post(PATH).contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(body)));
        }

        private long screenCount() {
            return count("SELECT COUNT(*) FROM signage_screens WHERE scope_id = " + sharedId);
        }
    }

    // ───────────────────────────── 修繕計画 CSV ─────────────────────────────

    @Nested
    @DisplayName("AC3: 修繕計画の CSV 取り込み")
    class RepairPlanCsv {

        @Autowired private ModuleDefinitionRepository moduleDefinitionRepository;
        @Autowired private TeamEnabledModuleRepository teamEnabledModuleRepository;
        @Autowired private TeamOrgMembershipRepository teamOrgMembershipRepository;
        private String csv;

        /** モジュールの検査（テンプレート・有効化・組織とチームのつながり）は実データで満たす。 */
        @BeforeEach
        void enableModule() {
            ModuleDefinitionEntity module = moduleDefinitionRepository.findBySlug("repair_longterm_plan")
                    .orElseGet(() -> moduleDefinitionRepository.saveAndFlush(ModuleDefinitionEntity.builder()
                            .name("修繕長期計画ダッシュボード").slug("repair_longterm_plan")
                            .moduleType(ModuleDefinitionEntity.ModuleType.OPTIONAL).moduleNumber(48)
                            .requiresPaidPlan(true).isActive(true).build()));
            teamEnabledModuleRepository.saveAndFlush(TeamEnabledModuleEntity.builder().teamId(sharedId)
                    .moduleId(module.getId()).isEnabled(true).trialUsed(false).build());
            teamOrgMembershipRepository.saveAndFlush(TeamOrgMembershipEntity.builder().teamId(sharedId)
                    .organizationId(sharedId).status(TeamOrgMembershipEntity.Status.ACTIVE)
                    .invitedAt(LocalDateTime.now()).build());
            Object category = em.createNativeQuery("SELECT MIN(category) FROM repair_plan_templates "
                    + "WHERE scope_type = 'SYSTEM' AND deleted_at IS NULL").getSingleResult();
            csv = "カテゴリ,項目名,説明,予定年,予定月,見積額,CPI基準年,状態,タグ\n"
                    + (category == null ? "外壁" : category) + ",種別検査の工事,,2030,4,1000000,2030,PLANNED,\n";
            when(redisTemplate.opsForValue().get(any())).thenReturn(csv);
            flushAndClear();
        }

        @ParameterizedTest
        @ValueSource(strings = {"TEAM", "team", "teams", "Teams"})
        @DisplayName("チームの経路は、同じ番号の組織だけの管理者には 403 で行が増えず、チームの管理者は取り込める")
        void チームの経路はチームの管理者だけ(String segment) throws Exception {
            assertError(preview(orgAdminId, segment), 403, C002);
            assertError(confirm(orgAdminId, segment), 403, C002);
            assertThat(itemCount()).isZero();

            assertThat(preview(teamAdminId, segment).getStatus()).isEqualTo(200);
            assertThat(confirm(teamAdminId, segment).getStatus()).isEqualTo(200);
            assertStoredItem("TEAM");
        }

        @ParameterizedTest
        @ValueSource(strings = {"ORGANIZATION", "organization", "organizations"})
        @DisplayName("組織の経路は組織の管理者だけが取り込め、organization_id の指定が無くても組織 ID が入る")
        void 組織の経路は組織の管理者だけ(String segment) throws Exception {
            assertError(previewWithoutOrganization(teamAdminId, segment), 403, C002);
            assertError(confirmWithoutOrganization(teamAdminId, segment), 403, C002);
            assertThat(itemCount()).isZero();

            assertThat(previewWithoutOrganization(orgAdminId, segment).getStatus()).isEqualTo(200);
            assertThat(confirmWithoutOrganization(orgAdminId, segment).getStatus()).isEqualTo(200);
            assertStoredItem("ORGANIZATION");
        }

        @Test
        @DisplayName("未知の種別は手前のモジュールの検査が 422 を返す（従来どおり）")
        void 未知の種別は422() throws Exception {
            assertThat(preview(orgAdminId, "unknown").getStatus()).isEqualTo(422);
            assertThat(confirm(orgAdminId, "unknown").getStatus()).isEqualTo(422);
            assertThat(itemCount()).isZero();
        }

        private static final String PATH = "/api/v1/{scopeType}/{scopeId}/repair-plan/items/import-csv";

        private MockHttpServletResponse preview(Long actor, String segment) throws Exception {
            return call(actor, multipart(PATH, segment, sharedId).file(csvFile())
                    .param("organization_id", sharedId.toString()));
        }

        private MockHttpServletResponse previewWithoutOrganization(Long actor, String segment) throws Exception {
            return call(actor, multipart(PATH, segment, sharedId).file(csvFile()));
        }

        private MockHttpServletResponse confirm(Long actor, String segment) throws Exception {
            return call(actor, confirmRequest(segment).param("organization_id", sharedId.toString()));
        }

        private MockHttpServletResponse confirmWithoutOrganization(Long actor, String segment) throws Exception {
            return call(actor, confirmRequest(segment));
        }

        private MockHttpServletRequestBuilder confirmRequest(String segment) {
            return post(PATH + "/confirm", segment, sharedId).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"preview_key\":\"scope-type-check\"}");
        }

        private MockMultipartFile csvFile() {
            return new MockMultipartFile("file", "items.csv", "text/csv", csv.getBytes(StandardCharsets.UTF_8));
        }

        private long itemCount() {
            return count("SELECT COUNT(*) FROM repair_plan_items WHERE scope_id = " + sharedId);
        }

        private void assertStoredItem(String scopeType) {
            em.flush();
            @SuppressWarnings("unchecked")
            List<Object[]> rows = em.createNativeQuery("SELECT CAST(scope_type AS CHAR), organization_id "
                    + "FROM repair_plan_items WHERE scope_id = :id").setParameter("id", sharedId).getResultList();
            assertThat(rows).hasSize(1);
            assertThat(rows.get(0)[0]).isEqualTo(scopeType);
            assertThat(((Number) rows.get(0)[1]).longValue()).isEqualTo(sharedId);
        }
    }

    // ───────────────────────────── 領収書の発行者設定 ─────────────────────────────

    @Nested
    @DisplayName("AC4: 領収書の発行者設定")
    class ReceiptIssuerSettings {

        private static final String PATH = "/api/v1/admin/receipt-settings";
        private static final String BODY = "{\"issuerName\":\"種別検査の発行者\",\"isQualifiedInvoicer\":false}";

        @ParameterizedTest
        @ValueSource(strings = {"PLATFORM", "platform"})
        @DisplayName("PLATFORM は番号が一致する組織・チームの管理者でも 4 入口とも 403 COMMON_002 で、行ができない")
        void PLATFORMは403(String scopeType) throws Exception {
            for (Long actor : List.of(orgAdminId, teamAdminId, systemAdminId)) {
                assertError(call(actor, scoped(get(PATH), scopeType)), 403, C002);
                assertError(call(actor, scoped(patch(PATH), scopeType)
                        .contentType(MediaType.APPLICATION_JSON).content(BODY)), 403, C002);
                assertError(call(actor, scoped(multipart(PATH + "/logo").file(
                        new MockMultipartFile("file", "logo.png", "image/png", new byte[]{1})), scopeType)), 403, C002);
                assertError(call(actor, scoped(delete(PATH + "/logo"), scopeType)), 403, C002);
            }
            assertThat(settingsCount()).isZero();
        }

        @Test
        @DisplayName("未知の種別は 400 COMMON_001")
        void 未知の種別は400() throws Exception {
            assertError(call(orgAdminId, scoped(get(PATH), "UNKNOWN")), 400, C001);
        }

        @ParameterizedTest
        @CsvSource({"TEAM,true", "team,true", "ORGANIZATION,false", "organization,false"})
        @DisplayName("チーム・組織は従来どおり、その種別の管理者だけが保存できる（表記の大小は問わない）")
        void 正しい種別は従来どおり(String scopeType, boolean team) throws Exception {
            Long admin = team ? teamAdminId : orgAdminId;
            Long other = team ? orgAdminId : teamAdminId;
            assertError(call(other, scoped(patch(PATH), scopeType)
                    .contentType(MediaType.APPLICATION_JSON).content(BODY)), 403, C002);
            assertThat(settingsCount()).isZero();
            assertThat(call(admin, scoped(patch(PATH), scopeType)
                    .contentType(MediaType.APPLICATION_JSON).content(BODY)).getStatus()).isEqualTo(200);
            assertThat(settingsCount()).isEqualTo(1);
        }

        private MockHttpServletRequestBuilder scoped(MockHttpServletRequestBuilder request, String scopeType) {
            return request.param("scopeType", scopeType).param("scopeId", sharedId.toString());
        }

        private long settingsCount() {
            return count("SELECT COUNT(*) FROM receipt_issuer_settings WHERE scope_id = " + sharedId);
        }
    }

    // ───────────────────────────── 募集 ─────────────────────────────

    @Nested
    @DisplayName("AC5: 募集のペナルティと無断欠席")
    class Recruitment {

        private static final String SCOPE = "/api/v1/scopes/{scopeType}/{scopeId}";
        private static final String RESOLUTION = "{\"resolution\":\"REVOKED\"}";

        @ParameterizedTest
        @ValueSource(strings = {"GLOBAL", "global", "PERSONAL", "personal", "UNKNOWN"})
        @DisplayName("ペナルティの設定の取得・更新と一覧は、チーム・組織以外を 400 COMMON_001 で拒否し、行ができない")
        void ペナルティは対象外の種別を400で拒否(String scopeType) throws Exception {
            for (Long actor : List.of(orgAdminId, teamAdminId, outsiderId)) {
                assertError(call(actor, get(SCOPE + "/penalty-settings", scopeType, sharedId)), 400, C001);
                assertError(call(actor, put(SCOPE + "/penalty-settings", scopeType, sharedId)
                        .contentType(MediaType.APPLICATION_JSON).content("{}")), 400, C001);
                assertError(call(actor, get(SCOPE + "/penalties", scopeType, sharedId)), 400, C001);
            }
            assertThat(settingCount()).isZero();
        }

        @ParameterizedTest
        @CsvSource({"TEAM,true", "team,true", "ORGANIZATION,false"})
        @DisplayName("ペナルティのチーム・組織は従来どおり、その種別の管理者だけが使える")
        void ペナルティの正しい種別は従来どおり(String scopeType, boolean team) throws Exception {
            Long admin = team ? teamAdminId : orgAdminId;
            Long other = team ? orgAdminId : teamAdminId;
            assertError(call(other, put(SCOPE + "/penalty-settings", scopeType, sharedId)
                    .contentType(MediaType.APPLICATION_JSON).content("{}")), 403, C002);
            assertThat(call(admin, get(SCOPE + "/penalty-settings", scopeType, sharedId)).getStatus()).isEqualTo(200);
            assertThat(call(admin, put(SCOPE + "/penalty-settings", scopeType, sharedId)
                    .contentType(MediaType.APPLICATION_JSON).content("{}")).getStatus()).isEqualTo(200);
            assertThat(call(admin, get(SCOPE + "/penalties", scopeType, sharedId)).getStatus()).isEqualTo(200);
            assertThat(settingCount()).isEqualTo(1);
        }

        @ParameterizedTest
        @ValueSource(strings = {"GLOBAL", "global", "UNKNOWN"})
        @DisplayName("無断欠席の記録・一覧・異議の解決は、GLOBAL と未知の種別を 400 COMMON_001 で拒否する")
        void 無断欠席は対象外の種別を400で拒否(String scopeType) throws Exception {
            for (Long actor : List.of(orgAdminId, teamAdminId, outsiderId)) {
                assertError(call(actor, get(SCOPE + "/no-shows", scopeType, sharedId)), 400, C001);
                assertError(call(actor, markNoShow(scopeType, sharedId)), 400, C001);
                assertError(call(actor, resolveDispute(scopeType, sharedId)), 400, C001);
            }
        }

        @Test
        @DisplayName("無断欠席の PERSONAL は従来どおり: 本人は自分の範囲を扱え、他人は不在と同じ 404")
        void 無断欠席の個人は従来どおり() throws Exception {
            assertThat(call(memberId, get(SCOPE + "/no-shows", "PERSONAL", memberId)).getStatus()).isEqualTo(200);
            assertThat(call(memberId, markNoShow("PERSONAL", memberId)).getStatus()).isEqualTo(404);
            assertThat(call(memberId, resolveDispute("PERSONAL", memberId)).getStatus()).isEqualTo(404);
            assertThat(call(orgAdminId, get(SCOPE + "/no-shows", "PERSONAL", memberId)).getStatus()).isEqualTo(404);
            assertThat(call(orgAdminId, markNoShow("PERSONAL", memberId)).getStatus()).isEqualTo(404);
            assertThat(call(orgAdminId, resolveDispute("PERSONAL", memberId)).getStatus()).isEqualTo(404);
        }

        @Test
        @DisplayName("無断欠席のチーム・組織の一覧は従来どおり、その種別の管理者だけが見られる")
        void 無断欠席の正しい種別は従来どおり() throws Exception {
            assertThat(call(teamAdminId, get(SCOPE + "/no-shows", "TEAM", sharedId)).getStatus()).isEqualTo(200);
            assertThat(call(orgAdminId, get(SCOPE + "/no-shows", "ORGANIZATION", sharedId)).getStatus()).isEqualTo(200);
            assertError(call(orgAdminId, get(SCOPE + "/no-shows", "TEAM", sharedId)), 403, C002);
            assertError(call(teamAdminId, get(SCOPE + "/no-shows", "ORGANIZATION", sharedId)), 403, C002);
        }

        private MockHttpServletRequestBuilder markNoShow(String scopeType, Long scopeId) {
            return post(SCOPE + "/recruitment-listings/{listingId}/participants/{participantId}/no-show",
                    scopeType, scopeId, Long.MAX_VALUE, Long.MAX_VALUE);
        }

        private MockHttpServletRequestBuilder resolveDispute(String scopeType, Long scopeId) {
            return patch(SCOPE + "/no-shows/{noShowId}/dispute", scopeType, scopeId, Long.MAX_VALUE)
                    .contentType(MediaType.APPLICATION_JSON).content(RESOLUTION);
        }

        private long settingCount() {
            return count("SELECT COUNT(*) FROM recruitment_penalty_settings WHERE scope_id = " + sharedId);
        }
    }

    // ───────────────────────────── 会員証の QR 認証 ─────────────────────────────

    @Nested
    @DisplayName("AC6: 会員証の QR 認証")
    class MemberCardVerify {

        @Autowired private MemberCardRepository memberCardRepository;
        @Autowired private QrTokenService qrTokenService;

        @Test
        @DisplayName("運営の共通会員証は、チームの管理者・組織の管理者・一般・部外者には 403 で、チェックインが残らない")
        void 運営の会員証は運営以外403() throws Exception {
            MemberCardEntity card = saveCard(com.mannschaft.app.membership.ScopeType.PLATFORM, null);
            for (Long actor : List.of(teamAdminId, orgAdminId, memberId, outsiderId)) {
                assertError(verify(actor, card), 403, C002);
            }
            assertThat(checkinCount(card)).isZero();
        }

        @Test
        @DisplayName("運営の共通会員証は SYSTEM_ADMIN が読み取れ、チェックインの記録と回数の更新まで終わる")
        void 運営の会員証はSYSTEM_ADMINが読み取れる() throws Exception {
            MemberCardEntity card = saveCard(com.mannschaft.app.membership.ScopeType.PLATFORM, null);
            MockHttpServletResponse response = verify(systemAdminId, card);
            assertThat(response.getStatus()).isEqualTo(200);
            JsonNode data = objectMapper.readTree(response.getContentAsString(StandardCharsets.UTF_8)).path("data");
            assertThat(data.path("verified").asBoolean()).isTrue();
            assertThat(checkinCount(card)).isEqualTo(1);
            assertThat(count("SELECT checkin_count FROM member_cards WHERE id = " + card.getId())).isEqualTo(1);
        }

        @Test
        @DisplayName("チーム・組織の会員証は従来どおりその種別の管理者だけが読み取れ、SYSTEM_ADMIN も 403")
        void チームと組織の会員証は従来どおり() throws Exception {
            MemberCardEntity teamCard = saveCard(com.mannschaft.app.membership.ScopeType.TEAM, sharedId);
            MemberCardEntity orgCard = saveCard(com.mannschaft.app.membership.ScopeType.ORGANIZATION, sharedId);
            for (Long actor : List.of(orgAdminId, systemAdminId, memberId)) {
                assertError(verify(actor, teamCard), 403, C002);
            }
            for (Long actor : List.of(teamAdminId, systemAdminId, memberId)) {
                assertError(verify(actor, orgCard), 403, C002);
            }
            assertThat(checkinCount(teamCard)).isZero();
            assertThat(checkinCount(orgCard)).isZero();
            assertThat(verify(teamAdminId, teamCard).getStatus()).isEqualTo(200);
            assertThat(verify(orgAdminId, orgCard).getStatus()).isEqualTo(200);
            assertThat(checkinCount(teamCard)).isEqualTo(1);
            assertThat(checkinCount(orgCard)).isEqualTo(1);
        }

        private MemberCardEntity saveCard(com.mannschaft.app.membership.ScopeType scopeType, Long scopeId) {
            return memberCardRepository.saveAndFlush(MemberCardEntity.builder().userId(memberId)
                    .scopeType(scopeType).scopeId(scopeId).cardCode(UUID.randomUUID().toString())
                    .cardNumber("ST-" + scopeType.name().charAt(0) + memberId).displayName("種別検査の会員")
                    .qrSecret(qrTokenService.generateSecret()).status(CardStatus.ACTIVE).build());
        }

        private MockHttpServletResponse verify(Long actor, MemberCardEntity card) throws Exception {
            String token = qrTokenService.generateMemberCardQrToken(card.getCardCode(), card.getQrSecret());
            return call(actor, post("/api/v1/member-cards/verify").contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(Map.of("qrToken", token))));
        }

        private long checkinCount(MemberCardEntity card) {
            return count("SELECT COUNT(*) FROM member_card_checkins WHERE member_card_id = " + card.getId());
        }
    }

    // ───────────────────────────── 補助 ─────────────────────────────

    private MockHttpServletResponse call(Long actor, MockHttpServletRequestBuilder request) throws Exception {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(actor.toString(), null, List.of()));
        return mockMvc.perform(request).andReturn().getResponse();
    }

    private void assertError(MockHttpServletResponse response, int status, String code) throws Exception {
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(body).isEqualTo(status);
        assertThat(objectMapper.readTree(body).path("error").path("code").asText()).isEqualTo(code);
    }

    private long count(String sql) {
        em.flush();
        return ((Number) em.createNativeQuery(sql).getSingleResult()).longValue();
    }

    private void flushAndClear() {
        em.flush();
        em.clear();
    }

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery("INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                        + "is_searchable, handle_searchable, contact_approval_required, online_visibility, dm_receive_from, "
                        + "encryption_key_version, locale, timezone, reporting_restricted, follow_list_visibility, "
                        + "care_notification_enabled, offline_only, created_at, updated_at) "
                        + "VALUES (:email, :lookup, '種別', '検査', '種別検査', 'ACTIVE', 1, 1, 1, 'NOBODY', 'ANYONE', 1, "
                        + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("lookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }
}
