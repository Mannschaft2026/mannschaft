package com.mannschaft.app.survey;

import com.fasterxml.jackson.databind.JsonNode;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261126-2258 試練: アンケートの下書き（DRAFT）は作成者本人だけが見られる（MC-261201-1917 回答）。
 *
 * <p>権限別（作成者 / 同チーム一般メンバー / 同チーム管理者 / 他テナント）に HTTP レベルで固定する。
 * 「不在と同一応答」は、存在しない ID を同じ URL 形で叩いた応答と status・error.code・error.message が
 * 一致することで確認する。</p>
 *
 * <ul>
 *   <li>AC-1: 非著者（一般・管理者）の一覧に他人の DRAFT が含まれない</li>
 *   <li>AC-2: 非著者の DRAFT 詳細は不在と同一応答</li>
 *   <li>AC-4: 作成者本人は自分の DRAFT を一覧・詳細で見られる</li>
 *   <li>AC-5: 他テナントは DRAFT も公開済みも取得できない（不在と同一応答）</li>
 *   <li>AC-6: 下書きしか無い状態で非著者が一覧 → 200・空・total=0</li>
 *   <li>AC-7: 除外は DB クエリ側（ページング総数が正しい）</li>
 *   <li>AC-9: 結果・CSV・回答者・個別回答・シリーズ比較・督促・管理操作も不在と同一応答</li>
 *   <li>AC-10: 組織スコープ（子チームの所属者からの閲覧を含む）でも同様</li>
 * </ul>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261126-2258: アンケート下書きは作成者のみ（権限別 IT）")
class SurveyDraftVisibilityIT extends AbstractMySqlIntegrationTest {

    private static final String TEAM_A_SLUG = "svdraft-team-a";
    private static final String TEAM_B_SLUG = "svdraft-team-b";
    private static final String ORG_O_SLUG = "svdraft-org-o";
    private static final String TEAM_EMPTY_SLUG = "svdraft-team-empty";
    private static final long MISSING_ID = 999_999_999L;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private SurveyRepository surveyRepository;
    @Autowired private SurveyQuestionRepository questionRepository;
    @PersistenceContext private EntityManager em;

    private Long teamAId;
    private Long teamBId;
    private Long teamEmptyId;
    private Long orgOId;

    private Long authorId;
    private Long memberId;
    private Long adminId;
    private Long outsiderAdminId;
    private Long orgAuthorId;
    private Long orgMemberId;
    private Long orgAdminId;

    private Long draftA;
    private Long publishedA;
    private Long draftOrg;
    private Long publishedOrg;
    private Long draftOnlyTeam;

    @BeforeEach
    void setUp() {
        teamAId = insertTeam("SVDRAFT チームA", TEAM_A_SLUG);
        teamBId = insertTeam("SVDRAFT チームB", TEAM_B_SLUG);
        teamEmptyId = insertTeam("SVDRAFT 下書きだけのチーム", TEAM_EMPTY_SLUG);
        orgOId = insertOrganization("SVDRAFT 組織O", ORG_O_SLUG);
        em.createNativeQuery("INSERT INTO team_org_memberships (team_id, organization_id, status, invited_at, created_at) "
                        + "VALUES (:t, :o, 'ACTIVE', NOW(), NOW())")
                .setParameter("t", teamAId).setParameter("o", orgOId).executeUpdate();

        authorId = insertUser("svdraft-author@example.com");
        memberId = insertUser("svdraft-member@example.com");
        adminId = insertUser("svdraft-admin@example.com");
        outsiderAdminId = insertUser("svdraft-outsider-admin@example.com");
        orgAuthorId = insertUser("svdraft-org-author@example.com");
        orgMemberId = insertUser("svdraft-org-member@example.com");
        orgAdminId = insertUser("svdraft-org-admin@example.com");

        for (Long u : List.of(authorId, memberId, adminId)) {
            MembershipTestHelper.insertMembership(em, u, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamAId, null);
        MembershipTestHelper.insertMembership(em, outsiderAdminId, ScopeType.TEAM, teamBId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, outsiderAdminId, "ADMIN", teamBId, null);
        MembershipTestHelper.insertMembership(em, memberId, ScopeType.TEAM, teamEmptyId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, authorId, ScopeType.TEAM, teamEmptyId, RoleKind.MEMBER);

        for (Long u : List.of(orgAuthorId, orgMemberId, orgAdminId)) {
            MembershipTestHelper.insertMembership(em, u, ScopeType.ORGANIZATION, orgOId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertUserRole(em, orgAdminId, "ADMIN", null, orgOId);

        draftA = insertSurvey("TEAM", teamAId, "SVDRAFT 下書きA", SurveyStatus.DRAFT, authorId, null);
        publishedA = insertSurvey("TEAM", teamAId, "SVDRAFT 公開A", SurveyStatus.PUBLISHED, authorId, null);
        draftOrg = insertSurvey("ORGANIZATION", orgOId, "SVDRAFT 組織下書き", SurveyStatus.DRAFT, orgAuthorId, null);
        publishedOrg = insertSurvey("ORGANIZATION", orgOId, "SVDRAFT 組織公開", SurveyStatus.PUBLISHED, orgAuthorId, null);
        draftOnlyTeam = insertSurvey("TEAM", teamEmptyId, "SVDRAFT 下書きのみ", SurveyStatus.DRAFT, authorId, null);
        insertQuestion(draftA, "SVDRAFT 設問");
        insertQuestion(publishedA, "SVDRAFT 公開設問");

        em.flush();
        em.clear();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-1 / AC-4 / AC-10 一覧
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("一覧（AC-1 / AC-4 / AC-6 / AC-7 / AC-10）")
    class ListSurveys {

        @Test
        @DisplayName("AC-1: 同チームの一般メンバーの一覧に他人の DRAFT は含まれない")
        void ac1_memberDoesNotSeeDraft() throws Exception {
            assertThat(listIds(memberId, "/api/v1/teams/{s}/surveys", TEAM_A_SLUG))
                    .contains(publishedA).doesNotContain(draftA);
        }

        @Test
        @DisplayName("AC-1: 同チームの管理者の一覧にも他人の DRAFT は含まれない（作成者のみ）")
        void ac1_adminDoesNotSeeOthersDraft() throws Exception {
            assertThat(listIds(adminId, "/api/v1/teams/{s}/surveys", TEAM_A_SLUG))
                    .contains(publishedA).doesNotContain(draftA);
        }

        @Test
        @DisplayName("AC-4: 作成者本人は自分の DRAFT を一覧で見られる")
        void ac4_authorSeesOwnDraft() throws Exception {
            assertThat(listIds(authorId, "/api/v1/teams/{s}/surveys", TEAM_A_SLUG))
                    .contains(publishedA, draftA);
        }

        @Test
        @DisplayName("AC-1: status=DRAFT で絞っても非著者には他人の DRAFT が出ない")
        void ac1_statusFilterDraftIsEmptyForNonAuthor() throws Exception {
            assertThat(listIds(adminId, "/api/v1/teams/{s}/surveys?status=DRAFT", TEAM_A_SLUG)).isEmpty();
            assertThat(listIds(authorId, "/api/v1/teams/{s}/surveys?status=DRAFT", TEAM_A_SLUG))
                    .containsExactly(draftA);
        }

        @Test
        @DisplayName("AC-6: 下書きしか無いチームを非著者が一覧すると 200・空・total=0")
        void ac6_onlyDraftsEmptyForNonAuthor() throws Exception {
            setAuth(memberId);
            mockMvc.perform(get("/api/v1/teams/{s}/surveys", TEAM_EMPTY_SLUG))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(0))
                    .andExpect(jsonPath("$.meta.total").value(0));
            setAuth(authorId);
            mockMvc.perform(get("/api/v1/teams/{s}/surveys", TEAM_EMPTY_SLUG))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.meta.total").value(1));
        }

        @Test
        @DisplayName("AC-7: 除外は DB 側。ページング総数・ページ内件数が正しい")
        void ac7_paginationCountsExcludeDrafts() throws Exception {
            // 他人の下書きを 4 件足す（計 5 件の DRAFT + 公開 1 件 + 追加公開 2 件）
            for (int i = 0; i < 4; i++) {
                insertSurvey("TEAM", teamAId, "SVDRAFT 追加下書き" + i, SurveyStatus.DRAFT, authorId, null);
            }
            insertSurvey("TEAM", teamAId, "SVDRAFT 追加公開1", SurveyStatus.PUBLISHED, authorId, null);
            insertSurvey("TEAM", teamAId, "SVDRAFT 追加公開2", SurveyStatus.PUBLISHED, authorId, null);
            em.flush();
            em.clear();

            setAuth(memberId);
            mockMvc.perform(get("/api/v1/teams/{s}/surveys?page=0&size=2", TEAM_A_SLUG))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(2))
                    .andExpect(jsonPath("$.meta.total").value(3))
                    .andExpect(jsonPath("$.meta.totalPages").value(2));
            setAuth(authorId);
            mockMvc.perform(get("/api/v1/teams/{s}/surveys?page=0&size=2", TEAM_A_SLUG))
                    .andExpect(jsonPath("$.meta.total").value(8));
        }

        @Test
        @DisplayName("AC-10: 組織スコープの一覧も同様（組織の一般メンバー・管理者に他人の DRAFT は出ない）")
        void ac10_orgScopeList() throws Exception {
            assertThat(listIds(orgMemberId, "/api/v1/organizations/{s}/surveys", ORG_O_SLUG))
                    .contains(publishedOrg).doesNotContain(draftOrg);
            assertThat(listIds(orgAdminId, "/api/v1/organizations/{s}/surveys", ORG_O_SLUG))
                    .contains(publishedOrg).doesNotContain(draftOrg);
            assertThat(listIds(orgAuthorId, "/api/v1/organizations/{s}/surveys", ORG_O_SLUG))
                    .contains(publishedOrg, draftOrg);
        }

        @Test
        @DisplayName("AC-10: 組織の子チームの所属者が組織スコープを一覧しても他人の DRAFT は出ない")
        void ac10_childTeamMemberOnOrgScope() throws Exception {
            assertThat(listIds(memberId, "/api/v1/organizations/{s}/surveys", ORG_O_SLUG))
                    .contains(publishedOrg).doesNotContain(draftOrg);
        }

        @Test
        @DisplayName("統計の下書き件数は本人の下書きのみ数える（件数から他人の下書きの存在を推測させない）")
        void stats_countsOnlyOwnDrafts() throws Exception {
            setAuth(memberId);
            mockMvc.perform(get("/api/v1/teams/{s}/surveys/stats", TEAM_A_SLUG))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.draft").value(0))
                    .andExpect(jsonPath("$.data.total").value(1));
            setAuth(authorId);
            mockMvc.perform(get("/api/v1/teams/{s}/surveys/stats", TEAM_A_SLUG))
                    .andExpect(jsonPath("$.data.draft").value(1))
                    .andExpect(jsonPath("$.data.total").value(2));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-2 / AC-4 / AC-5 詳細
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("詳細（AC-2 / AC-4 / AC-5）")
    class Detail {

        @Test
        @DisplayName("AC-2: 同チームの一般メンバーが他人の DRAFT 詳細を取ると不在と同一応答")
        void ac2_memberGetsAbsentResponse() throws Exception {
            assertSameAsAbsent(memberId, id -> get("/api/v1/teams/{s}/surveys/{id}", TEAM_A_SLUG, id), draftA);
        }

        @Test
        @DisplayName("AC-2: 同チームの管理者が他人の DRAFT 詳細を取ると不在と同一応答")
        void ac2_adminGetsAbsentResponse() throws Exception {
            assertSameAsAbsent(adminId, id -> get("/api/v1/teams/{s}/surveys/{id}", TEAM_A_SLUG, id), draftA);
        }

        @Test
        @DisplayName("AC-4: 作成者本人は自分の DRAFT 詳細を取得できる")
        void ac4_authorSeesOwnDraft() throws Exception {
            setAuth(authorId);
            mockMvc.perform(get("/api/v1/teams/{s}/surveys/{id}", TEAM_A_SLUG, draftA))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.id").value(draftA));
        }

        @Test
        @DisplayName("AC-4: 公開済みは一般メンバーも管理者も取得できる（回帰）")
        void published_stillVisible() throws Exception {
            for (Long u : List.of(memberId, adminId)) {
                setAuth(u);
                mockMvc.perform(get("/api/v1/teams/{s}/surveys/{id}", TEAM_A_SLUG, publishedA))
                        .andExpect(status().isOk());
            }
        }

        @Test
        @DisplayName("AC-5: 他テナントは DRAFT・公開済みとも不在と同一応答（自スコープ URL・相手スコープ URL とも）")
        void ac5_otherTenantGetsAbsentResponse() throws Exception {
            for (Long id : List.of(draftA, publishedA)) {
                assertSameAsAbsent(outsiderAdminId,
                        x -> get("/api/v1/teams/{s}/surveys/{id}", TEAM_B_SLUG, x), id);
                assertSameAsAbsent(outsiderAdminId,
                        x -> get("/api/v1/teams/{s}/surveys/{id}", TEAM_A_SLUG, x), id);
            }
        }

        @Test
        @DisplayName("AC-10: 組織スコープの DRAFT 詳細も非著者（組織管理者・子チーム所属者）は不在と同一応答")
        void ac10_orgDraftDetail() throws Exception {
            assertSameAsAbsent(orgAdminId, id -> get("/api/v1/organizations/{s}/surveys/{id}", ORG_O_SLUG, id), draftOrg);
            assertSameAsAbsent(memberId, id -> get("/api/v1/organizations/{s}/surveys/{id}", ORG_O_SLUG, id), draftOrg);
            setAuth(orgAuthorId);
            mockMvc.perform(get("/api/v1/organizations/{s}/surveys/{id}", ORG_O_SLUG, draftOrg))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-9 結果・CSV・回答者・個別回答・シリーズ・督促・管理操作
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("結果・出力・管理操作（AC-9）")
    class Outputs {

        @Test
        @DisplayName("AC-9: 結果取得は非著者（管理者含む）に不在と同一応答")
        void results() throws Exception {
            for (Long u : List.of(memberId, adminId)) {
                assertSameAsAbsent(u, id -> get("/api/v1/surveys/{id}/results", id), draftA);
            }
        }

        @Test
        @DisplayName("AC-9: 作成者本人は自分の DRAFT の結果を取得できる（回帰）")
        void results_author() throws Exception {
            setAuth(authorId);
            mockMvc.perform(get("/api/v1/surveys/{id}/results", draftA)).andExpect(status().isOk());
        }

        @Test
        @DisplayName("AC-9: 結果 CSV は非著者（管理者含む）に不在と同一応答")
        void csv() throws Exception {
            assertSameAsAbsent(adminId,
                    id -> get("/api/v1/teams/{s}/surveys/{id}/results/export", TEAM_A_SLUG, id), draftA);
            assertSameAsAbsent(memberId,
                    id -> get("/api/v1/teams/{s}/surveys/{id}/results/export", TEAM_A_SLUG, id), draftA);
        }

        @Test
        @DisplayName("AC-9: 回答者一覧・個別回答・チーム別内訳も不在と同一応答")
        void respondentsAndResponses() throws Exception {
            for (Long u : List.of(memberId, adminId)) {
                assertSameAsAbsent(u,
                        id -> get("/api/v1/teams/{s}/surveys/{id}/respondents", TEAM_A_SLUG, id), draftA);
                assertSameAsAbsent(u, id -> get("/api/v1/surveys/{id}/responses/{u}", id, authorId), draftA);
                assertSameAsAbsent(u, id -> get("/api/v1/surveys/{id}/results/team-breakdown", id), draftA);
            }
        }

        @Test
        @DisplayName("AC-9: 回答送信は非著者に不在と同一応答（従来の 409 INVALID_SURVEY_STATUS を返さない）")
        void submitResponse() throws Exception {
            assertSameAsAbsent(memberId, id -> post("/api/v1/surveys/{id}/responses", id)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"answers\":[]}"), draftA);
        }

        @Test
        @DisplayName("AC-9: シリーズ比較は他人の DRAFT だけのシリーズを不在と同一応答にし、公開済みの比較からは DRAFT を除く")
        void seriesComparison() throws Exception {
            insertSurvey("TEAM", teamAId, "SVDRAFT シリーズ下書き", SurveyStatus.DRAFT, authorId, "svdraft-series-only");
            insertSurvey("TEAM", teamAId, "SVDRAFT シリーズ公開", SurveyStatus.PUBLISHED, authorId, "svdraft-series-mix");
            Long mixDraft = insertSurvey("TEAM", teamAId, "SVDRAFT シリーズ混在下書き", SurveyStatus.DRAFT, authorId,
                    "svdraft-series-mix");
            em.flush();
            em.clear();

            // 下書きだけのシリーズ: 管理者でも不在（存在しないシリーズ）と同一応答
            setAuth(adminId);
            MvcResult absent = mockMvc.perform(get("/api/v1/surveys/series/{s}/comparison", "no-such-series"))
                    .andReturn();
            MvcResult onlyDraft = mockMvc.perform(get("/api/v1/surveys/series/{s}/comparison", "svdraft-series-only"))
                    .andReturn();
            assertThat(summary(onlyDraft)).isEqualTo(summary(absent));
            assertThat(onlyDraft.getResponse().getStatus()).isEqualTo(404);

            // 混在シリーズ: 管理者の比較に他人の DRAFT は載らない
            MvcResult mixed = mockMvc.perform(get("/api/v1/surveys/series/{s}/comparison", "svdraft-series-mix"))
                    .andExpect(status().isOk()).andReturn();
            assertThat(mixed.getResponse().getContentAsString(StandardCharsets.UTF_8))
                    .doesNotContain("SVDRAFT シリーズ混在下書き")
                    .contains("SVDRAFT シリーズ公開");
            assertThat(mixDraft).isNotNull();
        }

        @Test
        @DisplayName("AC-9: 管理操作（更新・公開・削除・複製）も他人の DRAFT は管理者に不在と同一応答")
        void manageOperations() throws Exception {
            assertSameAsAbsent(adminId, id -> patch("/api/v1/teams/{s}/surveys/{id}", TEAM_A_SLUG, id)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"x\"}"), draftA);
            assertSameAsAbsent(adminId,
                    id -> post("/api/v1/teams/{s}/surveys/{id}/publish", TEAM_A_SLUG, id), draftA);
            assertSameAsAbsent(adminId,
                    id -> post("/api/v1/teams/{s}/surveys/{id}/duplicate", TEAM_A_SLUG, id), draftA);
            assertSameAsAbsent(adminId,
                    id -> org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                            .delete("/api/v1/teams/{s}/surveys/{id}", TEAM_A_SLUG, id), draftA);
            assertSameAsAbsent(adminId, id -> post("/api/v1/surveys/{id}/remind", id), draftA);
            assertSameAsAbsent(adminId, id -> post("/api/v1/surveys/{id}/targets", id)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"userIds\":[1]}"), draftA);
            // 作成者本人は従来どおり操作できる（回帰）
            setAuth(authorId);
            mockMvc.perform(patch("/api/v1/teams/{s}/surveys/{id}", TEAM_A_SLUG, draftA)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"SVDRAFT 改題\"}"))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    /** 同じ URL 形で「存在しない ID」を叩いた応答と、指定 ID の応答が status・code・message まで一致する。 */
    private void assertSameAsAbsent(Long userId, Function<Long, MockHttpServletRequestBuilder> request, Long targetId)
            throws Exception {
        setAuth(userId);
        MvcResult absent = mockMvc.perform(request.apply(MISSING_ID)).andReturn();
        MvcResult actual = mockMvc.perform(request.apply(targetId)).andReturn();
        assertThat(absent.getResponse().getStatus())
                .as("前提: 不在 ID は 4xx であること（テスト自体の健全性）").isGreaterThanOrEqualTo(400);
        assertThat(summary(actual)).as("非著者への応答は不在と一致すること").isEqualTo(summary(absent));
    }

    private String summary(MvcResult r) throws Exception {
        String body = r.getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode node = body.isBlank() ? objectMapper.createObjectNode() : objectMapper.readTree(body);
        return r.getResponse().getStatus() + "|" + node.path("error").path("code").asText()
                + "|" + node.path("error").path("message").asText();
    }

    private List<Long> listIds(Long userId, String urlTemplate, String slug) throws Exception {
        setAuth(userId);
        String body = mockMvc.perform(get(urlTemplate, slug).param("size", "100"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        List<Long> ids = new ArrayList<>();
        for (JsonNode n : objectMapper.readTree(body).path("data")) {
            ids.add(n.path("id").asLong());
        }
        return ids;
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private Long insertSurvey(String scopeType, Long scopeId, String title, SurveyStatus status,
                              Long createdBy, String seriesId) {
        return surveyRepository.save(SurveyEntity.builder()
                .scopeType(scopeType).scopeId(scopeId).title(title).status(status)
                .createdBy(createdBy).seriesId(seriesId).build()).getId();
    }

    private void insertQuestion(Long surveyId, String text) {
        questionRepository.save(SurveyQuestionEntity.builder()
                .surveyId(surveyId).questionType(QuestionType.FREE_TEXT).questionText(text)
                .isRequired(false).displayOrder(0).build());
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
                                + "VALUES (:email, 'SVDRAFT', 'テスト', 'SVDRAFT テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", email)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM users WHERE email = :email")
                .setParameter("email", email).getSingleResult()).longValue();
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
