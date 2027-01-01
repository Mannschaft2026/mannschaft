package com.mannschaft.app.survey;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.survey.entity.SurveyEntity;
import com.mannschaft.app.survey.entity.SurveyQuestionEntity;
import com.mannschaft.app.survey.repository.SurveyQuestionRepository;
import com.mannschaft.app.survey.repository.SurveyRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.OptimisticLockException;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261230-1144 試練: 公開後のアンケートは匿名設定を含めて変更できない（F05.4 PATCH は DRAFT のみ）。
 *
 * <p>匿名で回答を集めた後に記名へ切り替えると個別回答が読めてしまうため、HTTP で回答を送ってから
 * 更新を試み、拒否と DB の値が変わらないことを固定する。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261230-1144: 公開後のアンケートは匿名設定を含めて変更できない")
class SurveyAnonymityFreezeIT extends AbstractMySqlIntegrationTest {

    private static final String TEAM_A_SLUG = "svfreeze-team-a";
    private static final String TEAM_B_SLUG = "svfreeze-team-b";
    private static final String ORG_O_SLUG = "svfreeze-org-o";
    private static final String TEAM_URL = "/api/v1/teams/{s}/surveys";
    private static final String ORG_URL = "/api/v1/organizations/{s}/surveys";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private SurveyRepository surveyRepository;
    @Autowired private SurveyQuestionRepository questionRepository;
    @PersistenceContext private EntityManager em;

    private Long teamAId;
    private Long orgOId;

    private Long authorId;
    private Long memberId;
    private Long adminId;
    private Long deputyId;
    private Long outsiderAdminId;
    private Long orgAuthorId;
    private Long orgMemberId;
    private Long orgAdminId;
    private Long orgDeputyId;

    @BeforeEach
    void setUp() {
        teamAId = insertTeam("SVFREEZE チームA", TEAM_A_SLUG);
        Long teamBId = insertTeam("SVFREEZE チームB", TEAM_B_SLUG);
        orgOId = insertOrganization("SVFREEZE 組織O", ORG_O_SLUG);

        authorId = insertUser("svfreeze-author@example.com");
        memberId = insertUser("svfreeze-member@example.com");
        adminId = insertUser("svfreeze-admin@example.com");
        deputyId = insertUser("svfreeze-deputy@example.com");
        outsiderAdminId = insertUser("svfreeze-outsider@example.com");
        orgAuthorId = insertUser("svfreeze-org-author@example.com");
        orgMemberId = insertUser("svfreeze-org-member@example.com");
        orgAdminId = insertUser("svfreeze-org-admin@example.com");
        orgDeputyId = insertUser("svfreeze-org-deputy@example.com");

        for (Long u : List.of(authorId, memberId, adminId, deputyId)) {
            MembershipTestHelper.insertMembership(em, u, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamAId, null);
        MembershipTestHelper.insertUserRole(em, deputyId, "DEPUTY_ADMIN", teamAId, null);
        MembershipTestHelper.grantTeamDeputyPermission(em, deputyId, teamAId, "MANAGE_SURVEYS");
        MembershipTestHelper.insertMembership(em, outsiderAdminId, ScopeType.TEAM, teamBId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, outsiderAdminId, "ADMIN", teamBId, null);

        for (Long u : List.of(orgAuthorId, orgMemberId, orgAdminId, orgDeputyId)) {
            MembershipTestHelper.insertMembership(em, u, ScopeType.ORGANIZATION, orgOId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertUserRole(em, orgAdminId, "ADMIN", null, orgOId);
        MembershipTestHelper.insertUserRole(em, orgDeputyId, "DEPUTY_ADMIN", null, orgOId);
        MembershipTestHelper.grantOrganizationDeputyPermission(em, orgDeputyId, orgOId, "MANAGE_SURVEYS");

        em.flush();
        em.clear();
    }

    @Test
    @DisplayName("AC-1: 回答のある匿名アンケートは作成者・ADMIN・MANAGE_SURVEYS 保有者でも記名へ変更できない")
    void ac1_anonymousWithResponseCannotBeDeanonymized() throws Exception {
        Fixture f = published("TEAM", teamAId, authorId, true);
        answer(f, memberId);

        for (Long u : List.of(authorId, adminId, deputyId)) {
            expectFrozen(update(u, TEAM_URL, TEAM_A_SLUG, f.surveyId(), "{\"isAnonymous\":false}"));
            assertThat(reload(f.surveyId()).getIsAnonymous()).isTrue();
            expectIndividualResponseForbidden(u, f.surveyId(), memberId);
        }
    }

    @Test
    @DisplayName("AC-2: 回答が0件でも公開済みの匿名設定は変更できない")
    void ac2_publishedWithoutResponseIsFrozen() throws Exception {
        Fixture f = published("TEAM", teamAId, authorId, true);

        expectFrozen(update(authorId, TEAM_URL, TEAM_A_SLUG, f.surveyId(), "{\"isAnonymous\":false}"));
        assertThat(reload(f.surveyId()).getIsAnonymous()).isTrue();
    }

    @Test
    @DisplayName("AC-3: 締切後（CLOSED）は匿名設定を変更できない")
    void ac3_closedIsFrozen() throws Exception {
        Fixture f = published("TEAM", teamAId, authorId, true);
        answer(f, memberId);
        setAuth(authorId);
        mockMvc.perform(post(TEAM_URL + "/{id}/close", TEAM_A_SLUG, f.surveyId()))
                .andExpect(status().isOk());

        expectFrozen(update(authorId, TEAM_URL, TEAM_A_SLUG, f.surveyId(), "{\"isAnonymous\":false}"));
        assertThat(reload(f.surveyId()).getStatus()).isEqualTo(SurveyStatus.CLOSED);
        assertThat(reload(f.surveyId()).getIsAnonymous()).isTrue();
    }

    @Test
    @DisplayName("AC-3: ARCHIVED は匿名設定を変更できない")
    void ac3_archivedIsFrozen() throws Exception {
        Fixture f = published("TEAM", teamAId, authorId, true);
        answer(f, memberId);
        SurveyEntity survey = reload(f.surveyId());
        survey.archive();
        em.flush();
        em.clear();

        expectFrozen(update(authorId, TEAM_URL, TEAM_A_SLUG, f.surveyId(), "{\"isAnonymous\":false}"));
        assertThat(reload(f.surveyId()).getStatus()).isEqualTo(SurveyStatus.ARCHIVED);
        assertThat(reload(f.surveyId()).getIsAnonymous()).isTrue();
    }

    @Test
    @DisplayName("AC-4: 公開済みの記名アンケート（回答あり・なし）は匿名へも変更できない")
    void ac4_namedCannotBecomeAnonymous() throws Exception {
        Fixture answered = published("TEAM", teamAId, authorId, false);
        answer(answered, memberId);
        Fixture unanswered = published("TEAM", teamAId, authorId, false);

        for (Fixture f : List.of(answered, unanswered)) {
            expectFrozen(update(authorId, TEAM_URL, TEAM_A_SLUG, f.surveyId(), "{\"isAnonymous\":true}"));
            assertThat(reload(f.surveyId()).getIsAnonymous()).isFalse();
        }
    }

    @Test
    @DisplayName("AC-5: isAnonymous を含まない更新も公開後は拒否し、どの項目も変えない")
    void ac5_otherFieldsAreFrozenToo() throws Exception {
        Fixture f = published("TEAM", teamAId, authorId, true);
        SurveyEntity before = reload(f.surveyId());

        for (String body : List.of(
                "{\"title\":\"SVFREEZE 改題\"}",
                "{\"description\":\"SVFREEZE 説明\"}",
                "{\"expiresAt\":\"2099-01-01T00:00:00\"}",
                "{\"allowMultipleSubmissions\":true,\"resultsVisibility\":\"AFTER_CLOSE\","
                        + "\"unrespondedVisibility\":\"ALL_MEMBERS\",\"autoPostToTimeline\":true,"
                        + "\"includeSupporters\":true}")) {
            expectFrozen(update(authorId, TEAM_URL, TEAM_A_SLUG, f.surveyId(), body));
        }

        assertThat(reload(f.surveyId())).usingRecursiveComparison().isEqualTo(before);
    }

    @Test
    @DisplayName("AC-6: 下書きは匿名・記名のどちらへも変更できる")
    void ac6_draftCanSwitchBothWays() throws Exception {
        Fixture f = draft("TEAM", teamAId, authorId, true);

        for (boolean anonymous : new boolean[] {false, true}) {
            update(authorId, TEAM_URL, TEAM_A_SLUG, f.surveyId(), "{\"isAnonymous\":" + anonymous + "}")
                    .andExpect(status().isOk());
            assertThat(reload(f.surveyId()).getIsAnonymous()).isEqualTo(anonymous);
        }
    }

    @Test
    @DisplayName("AC-7: 権限の無い者には状態より先に認可の応答を返し、409 にしない")
    void ac7_authorizationComesFirst() throws Exception {
        Fixture f = published("TEAM", teamAId, authorId, true);
        String body = "{\"isAnonymous\":false}";

        update(memberId, TEAM_URL, TEAM_A_SLUG, f.surveyId(), body)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("SURVEY_022"));
        // 他チームの ADMIN: 相手チームの URL は権限なし、自チームの URL は不在扱い
        update(outsiderAdminId, TEAM_URL, TEAM_A_SLUG, f.surveyId(), body)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("SURVEY_022"));
        update(outsiderAdminId, TEAM_URL, TEAM_B_SLUG, f.surveyId(), body)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("SURVEY_001"));
        assertThat(reload(f.surveyId()).getIsAnonymous()).isTrue();
    }

    @Test
    @DisplayName("AC-8: 組織スコープでも公開済みの匿名アンケートは記名へ変更できない")
    void ac8_organizationScopeIsFrozen() throws Exception {
        Fixture f = published("ORGANIZATION", orgOId, orgAuthorId, true);
        answer(f, orgMemberId);

        for (Long u : List.of(orgAuthorId, orgAdminId, orgDeputyId)) {
            expectFrozen(update(u, ORG_URL, ORG_O_SLUG, f.surveyId(), "{\"isAnonymous\":false}"));
            assertThat(reload(f.surveyId()).getIsAnonymous()).isTrue();
            expectIndividualResponseForbidden(u, f.surveyId(), orgMemberId);
        }
    }

    @Test
    @DisplayName("AC-9: 下書きを読んだ後に公開されて version が進んだら、楽観ロックで上書きしない")
    void ac9_staleDraftUpdateIsRejectedByOptimisticLock() throws Exception {
        Fixture f = draft("TEAM", teamAId, authorId, true);
        // 更新側が下書きを読んだ状態を作り、その後に別の更新（公開）が入ったことを DB だけに反映する
        assertThat(surveyRepository.findById(f.surveyId())).isPresent();
        em.createNativeQuery("UPDATE surveys SET status = 'PUBLISHED', version = version + 1 WHERE id = :id")
                .setParameter("id", f.surveyId()).executeUpdate();

        assertThatThrownBy(() -> {
            update(authorId, TEAM_URL, TEAM_A_SLUG, f.surveyId(), "{\"isAnonymous\":false}");
            em.flush();
        }).isInstanceOf(OptimisticLockException.class);

        em.clear();
        assertThat(surveyRepository.findById(f.surveyId()).orElseThrow().getIsAnonymous()).isTrue();
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private record Fixture(Long surveyId, Long questionId) {
    }

    private Fixture draft(String scopeType, Long scopeId, Long createdBy, boolean anonymous) {
        Long surveyId = surveyRepository.save(SurveyEntity.builder()
                .scopeType(scopeType).scopeId(scopeId).title("SVFREEZE アンケート")
                .isAnonymous(anonymous).createdBy(createdBy).build()).getId();
        Long questionId = questionRepository.save(SurveyQuestionEntity.builder()
                .surveyId(surveyId).questionType(QuestionType.FREE_TEXT).questionText("SVFREEZE 設問")
                .isRequired(false).displayOrder(0).build()).getId();
        em.flush();
        em.clear();
        return new Fixture(surveyId, questionId);
    }

    /** 下書きを作って公開 API で公開する。 */
    private Fixture published(String scopeType, Long scopeId, Long createdBy, boolean anonymous) throws Exception {
        Fixture f = draft(scopeType, scopeId, createdBy, anonymous);
        boolean team = "TEAM".equals(scopeType);
        setAuth(createdBy);
        mockMvc.perform(post((team ? TEAM_URL : ORG_URL) + "/{id}/publish",
                        team ? TEAM_A_SLUG : ORG_O_SLUG, f.surveyId()))
                .andExpect(status().isOk());
        em.flush();
        em.clear();
        return f;
    }

    private void answer(Fixture f, Long userId) throws Exception {
        setAuth(userId);
        mockMvc.perform(post("/api/v1/surveys/{id}/responses", f.surveyId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"answers\":[{\"questionId\":" + f.questionId()
                                + ",\"textResponse\":\"SVFREEZE 回答\"}]}"))
                .andExpect(status().isCreated());
        em.flush();
        em.clear();
    }

    private ResultActions update(Long userId, String url, String slug, Long surveyId, String body) throws Exception {
        setAuth(userId);
        return mockMvc.perform(patch(url + "/{id}", slug, surveyId)
                .contentType(MediaType.APPLICATION_JSON).content(body.getBytes(StandardCharsets.UTF_8)));
    }

    private void expectFrozen(ResultActions result) throws Exception {
        result.andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("SURVEY_004"));
    }

    private void expectIndividualResponseForbidden(Long viewerId, Long surveyId, Long respondentId) throws Exception {
        setAuth(viewerId);
        mockMvc.perform(get("/api/v1/surveys/{id}/responses/{u}", surveyId, respondentId))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("SURVEY_018"));
    }

    private SurveyEntity reload(Long surveyId) {
        em.flush();
        em.clear();
        return surveyRepository.findById(surveyId).orElseThrow();
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'SVFREEZE', 'テスト', 'SVFREEZE テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam(String name, String slug) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, :slug, NOW(), NOW())")
                .setParameter("name", name).setParameter("slug", slug).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }

    private Long insertOrganization(String name, String slug) {
        em.createNativeQuery(
                        "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                                + "supporter_enabled, version, slug, created_at, updated_at) "
                                + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, :slug, NOW(), NOW())")
                .setParameter("name", name).setParameter("slug", slug).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }
}
