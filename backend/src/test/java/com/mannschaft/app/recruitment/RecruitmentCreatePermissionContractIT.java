package com.mannschaft.app.recruitment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.recruitment.entity.RecruitmentCategoryEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentTemplateEntity;
import com.mannschaft.app.recruitment.repository.RecruitmentCategoryRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentTemplateRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 募集作成の認可契約テスト（CMP-261005-2105 ⑧。マスター裁可 2026-12-17: 仕様どおり MANAGE_RECRUITMENTS に揃える）。
 *
 * <p>仕様（F03.11 §13・F22.1 04_security §1.1）: ADMIN は自動付与、DEPUTY_ADMIN は手動付与（権限グループ）。
 * 通常作成（チーム・組織）とテンプレート経由作成（チーム・組織）の 4 EP を同じ表で固定する。</p>
 * <pre>
 * ADMIN                    | 201
 * 権限付与済み DEPUTY_ADMIN | 201
 * 権限なし DEPUTY_ADMIN     | 403 COMMON_002
 * 一般 MEMBER              | 403 COMMON_002
 * 他スコープの ADMIN        | 403 COMMON_002（非所属）
 * 非所属 SYSTEM_ADMIN       | 403 COMMON_002（運用管理専用）
 * </pre>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("募集作成 MANAGE_RECRUITMENTS 認可契約テスト（CMP-261005-2105 ⑧）")
class RecruitmentCreatePermissionContractIT extends AbstractMySqlIntegrationTest {

    private static final String C002 = CommonErrorCode.COMMON_002.getCode();

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private RecruitmentCategoryRepository categoryRepository;
    @Autowired
    private RecruitmentTemplateRepository templateRepository;

    @MockitoBean
    private com.mannschaft.app.payment.stripe.StripePaymentProvider stripePaymentProvider;

    @PersistenceContext
    private EntityManager em;

    private Long teamAId;
    private Long teamBId;
    private Long orgId;
    private Long orgBId;
    private Long categoryId;
    private Long templateTeamId;
    private Long templateOrgId;

    private Long adminId;
    private Long grantedDeputyId;
    private Long ungrantedDeputyId;
    private Long memberId;
    private Long otherTeamAdminId;
    private Long systemAdminId;
    private Long orgAdminId;
    private Long orgGrantedDeputyId;
    private Long orgUngrantedDeputyId;
    private Long orgMemberId;
    private Long otherOrgAdminId;

    @BeforeEach
    void setUp() {
        teamAId = insertTeam("CRPERM チームA");
        teamBId = insertTeam("CRPERM チームB");
        orgId = insertOrganization("CRPERM 組織");
        orgBId = insertOrganization("CRPERM 他組織");

        // 試験基盤は Flyway のシードが無いため、本番マイグレーション（V183）の写しで権限カタログを用意する
        em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                + "SELECT 'MANAGE_RECRUITMENTS', '募集（札）管理', 'TEAM', NOW(), NOW() FROM DUAL "
                + "WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = 'MANAGE_RECRUITMENTS')").executeUpdate();

        adminId = insertUser("crperm-admin@example.com");
        grantedDeputyId = insertUser("crperm-granted@example.com");
        ungrantedDeputyId = insertUser("crperm-ungranted@example.com");
        memberId = insertUser("crperm-member@example.com");
        otherTeamAdminId = insertUser("crperm-other-admin@example.com");
        systemAdminId = insertUser("crperm-sysadmin@example.com");
        orgAdminId = insertUser("crperm-org-admin@example.com");
        orgGrantedDeputyId = insertUser("crperm-org-granted@example.com");
        orgUngrantedDeputyId = insertUser("crperm-org-ungranted@example.com");
        orgMemberId = insertUser("crperm-org-member@example.com");
        otherOrgAdminId = insertUser("crperm-other-org-admin@example.com");

        member(adminId, ScopeType.TEAM, teamAId, "ADMIN");
        member(grantedDeputyId, ScopeType.TEAM, teamAId, "DEPUTY_ADMIN");
        member(ungrantedDeputyId, ScopeType.TEAM, teamAId, "DEPUTY_ADMIN");
        MembershipTestHelper.insertMembership(em, memberId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        member(otherTeamAdminId, ScopeType.TEAM, teamBId, "ADMIN");
        MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);
        MembershipTestHelper.grantTeamDeputyPermission(em, grantedDeputyId, teamAId, "MANAGE_RECRUITMENTS");

        member(orgAdminId, ScopeType.ORGANIZATION, orgId, "ADMIN");
        member(orgGrantedDeputyId, ScopeType.ORGANIZATION, orgId, "DEPUTY_ADMIN");
        member(orgUngrantedDeputyId, ScopeType.ORGANIZATION, orgId, "DEPUTY_ADMIN");
        MembershipTestHelper.insertMembership(em, orgMemberId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        member(otherOrgAdminId, ScopeType.ORGANIZATION, orgBId, "ADMIN");
        MembershipTestHelper.grantOrganizationDeputyPermission(em, orgGrantedDeputyId, orgId, "MANAGE_RECRUITMENTS");

        categoryId = categoryRepository.save(RecruitmentCategoryEntity.builder()
                .code("CRPERM_TEST")
                .nameI18nKey("recruitment.category.crpermTest")
                .defaultParticipationType(RecruitmentParticipationType.INDIVIDUAL)
                .displayOrder(0)
                .isActive(true)
                .build()).getId();
        templateTeamId = insertTemplate(RecruitmentScopeType.TEAM, teamAId);
        templateOrgId = insertTemplate(RecruitmentScopeType.ORGANIZATION, orgId);
        em.flush();
        em.clear();
    }

    @Nested
    @DisplayName("チーム通常作成 POST /teams/{teamId}/recruitment-listings")
    class TeamCreate {

        @Test
        @DisplayName("AC-5: ADMIN と権限付与 DEPUTY は 201")
        void 権限者は201() throws Exception {
            for (Long actor : List.of(adminId, grantedDeputyId)) {
                setAuth(actor);
                assertThat(status(createTeam(teamAId))).as("actor=" + actor).isEqualTo(201);
            }
        }

        @Test
        @DisplayName("AC-5: 権限なし DEPUTY・MEMBER は 403 COMMON_002 で募集は作られない")
        void 権限なしは403() throws Exception {
            long before = listingCount();
            for (Long actor : List.of(ungrantedDeputyId, memberId)) {
                setAuth(actor);
                expectError(createTeam(teamAId), 403, C002);
            }
            assertThat(listingCount()).isEqualTo(before);
        }

        @Test
        @DisplayName("AC-6: 他チームの ID を指定した直接呼び出しは非所属として 403（他チーム ADMIN）")
        void 他チームは拒否() throws Exception {
            setAuth(otherTeamAdminId);
            expectError(createTeam(teamAId), 403, C002);
        }

        @Test
        @DisplayName("AC-7: 非所属 SYSTEM_ADMIN の作成も 403（運用管理専用）")
        void SYSTEM_ADMINは拒否() throws Exception {
            setAuth(systemAdminId);
            expectError(createTeam(teamAId), 403, C002);
        }
    }

    @Nested
    @DisplayName("チームのテンプレート経由作成 POST /teams/{teamId}/recruitment-listings/from-template")
    class TeamFromTemplate {

        @Test
        @DisplayName("AC-5: ADMIN と権限付与 DEPUTY は 201")
        void 権限者は201() throws Exception {
            for (Long actor : List.of(adminId, grantedDeputyId)) {
                setAuth(actor);
                assertThat(status(fromTemplate("teams", teamAId, templateTeamId))).as("actor=" + actor).isEqualTo(201);
            }
        }

        @Test
        @DisplayName("AC-5/6/7: 権限なし DEPUTY・MEMBER・他チーム ADMIN・SYSTEM_ADMIN は 403 COMMON_002")
        void 権限なしは403() throws Exception {
            long before = listingCount();
            for (Long actor : List.of(ungrantedDeputyId, memberId, otherTeamAdminId, systemAdminId)) {
                setAuth(actor);
                expectError(fromTemplate("teams", teamAId, templateTeamId), 403, C002);
            }
            assertThat(listingCount()).isEqualTo(before);
        }
    }

    @Nested
    @DisplayName("組織通常作成 POST /organizations/{orgId}/recruitment-listings")
    class OrgCreate {

        @Test
        @DisplayName("AC-23: 組織 ADMIN と権限付与 DEPUTY は 201")
        void 権限者は201() throws Exception {
            for (Long actor : List.of(orgAdminId, orgGrantedDeputyId)) {
                setAuth(actor);
                assertThat(status(createOrg(orgId))).as("actor=" + actor).isEqualTo(201);
            }
        }

        @Test
        @DisplayName("AC-23: 権限なし DEPUTY・MEMBER・他組織 ADMIN・非所属 SYSTEM_ADMIN は 403 COMMON_002")
        void 権限なしは403() throws Exception {
            long before = listingCount();
            for (Long actor : List.of(orgUngrantedDeputyId, orgMemberId, otherOrgAdminId, systemAdminId)) {
                setAuth(actor);
                expectError(createOrg(orgId), 403, C002);
            }
            assertThat(listingCount()).isEqualTo(before);
        }
    }

    @Nested
    @DisplayName("組織のテンプレート経由作成 POST /organizations/{orgId}/recruitment-listings/from-template")
    class OrgFromTemplate {

        @Test
        @DisplayName("AC-23: 組織 ADMIN と権限付与 DEPUTY は 201")
        void 権限者は201() throws Exception {
            for (Long actor : List.of(orgAdminId, orgGrantedDeputyId)) {
                setAuth(actor);
                assertThat(status(fromTemplate("organizations", orgId, templateOrgId))).as("actor=" + actor)
                        .isEqualTo(201);
            }
        }

        @Test
        @DisplayName("AC-23: 権限なし DEPUTY・MEMBER・他組織 ADMIN・非所属 SYSTEM_ADMIN は 403 COMMON_002")
        void 権限なしは403() throws Exception {
            long before = listingCount();
            for (Long actor : List.of(orgUngrantedDeputyId, orgMemberId, otherOrgAdminId, systemAdminId)) {
                setAuth(actor);
                expectError(fromTemplate("organizations", orgId, templateOrgId), 403, C002);
            }
            assertThat(listingCount()).isEqualTo(before);
        }
    }

    // ---- ヘルパ ----

    private RequestBuilder createTeam(Long teamId) {
        return post("/api/v1/teams/{teamId}/recruitment-listings", teamId)
                .contentType(MediaType.APPLICATION_JSON).content(json(createBody()));
    }

    private RequestBuilder createOrg(Long organizationId) {
        return post("/api/v1/organizations/{orgId}/recruitment-listings", organizationId)
                .contentType(MediaType.APPLICATION_JSON).content(json(createBody()));
    }

    private RequestBuilder fromTemplate(String scopePath, Long scopeId, Long templateId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("templateId", templateId);
        body.put("startAt", LocalDateTime.now().plusDays(30).withNano(0).toString());
        return post("/api/v1/" + scopePath + "/{id}/recruitment-listings/from-template", scopeId)
                .contentType(MediaType.APPLICATION_JSON).content(json(body));
    }

    private Map<String, Object> createBody() {
        LocalDateTime start = LocalDateTime.now().plusDays(30).withNano(0);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("categoryId", categoryId);
        body.put("title", "CRPERM 募集");
        body.put("participationType", "INDIVIDUAL");
        body.put("startAt", start.toString());
        body.put("endAt", start.plusHours(2).toString());
        body.put("applicationDeadline", start.minusDays(1).toString());
        body.put("autoCancelAt", start.minusDays(2).toString());
        body.put("capacity", 10);
        body.put("minCapacity", 1);
        body.put("paymentEnabled", false);
        body.put("visibility", "SCOPE_ONLY");
        body.put("location", "CRPERM 会場");
        return body;
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private long listingCount() {
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM recruitment_listings").getSingleResult())
                .longValue();
    }

    private int status(RequestBuilder request) throws Exception {
        return mockMvc.perform(request).andReturn().getResponse().getStatus();
    }

    private void expectError(RequestBuilder request, int expectedStatus, String expectedCode) throws Exception {
        MvcResult result = mockMvc.perform(request).andReturn();
        String body = result.getResponse().getContentAsString();
        JsonNode error = body.isBlank() ? null : objectMapper.readTree(body).path("error");
        assertThat(result.getResponse().getStatus()).as(body).isEqualTo(expectedStatus);
        assertThat(error == null ? null : error.path("code").asText(null)).as(body).isEqualTo(expectedCode);
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private void member(Long userId, ScopeType type, Long scopeId, String role) {
        MembershipTestHelper.insertMembership(em, userId, type, scopeId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, userId, role,
                type == ScopeType.TEAM ? scopeId : null, type == ScopeType.ORGANIZATION ? scopeId : null);
    }

    private Long insertTemplate(RecruitmentScopeType scopeType, Long scopeId) {
        return templateRepository.save(RecruitmentTemplateEntity.builder()
                .scopeType(scopeType)
                .scopeId(scopeId)
                .categoryId(categoryId)
                .templateName("CRPERM テンプレート")
                .title("CRPERM テンプレート募集")
                .defaultLocation("CRPERM 会場")
                .createdBy(adminId)
                .build()).getId();
    }

    private Long insertUser(String email) {
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, 'CRPERM', 'テスト', 'CRPERM テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", email)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM users WHERE email = :email")
                .setParameter("email", email)
                .getSingleResult()).longValue();
    }

    private Long insertTeam(String name) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('crp-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    private Long insertOrganization(String name) {
        em.createNativeQuery(
                        "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                                + "supporter_enabled, version, slug, created_at, updated_at) "
                                + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                                + "CONCAT('crp-o-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }
}
