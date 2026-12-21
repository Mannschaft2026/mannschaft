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
 * CMP-261126-2258 試練: アンケートの下書き（DRAFT）は作成者本人と管理権限者だけが見られる（MC-261201-1917 回答 (a)）。
 *
 * <p>権限別（作成者 / 同チーム一般メンバー / ADMIN / MANAGE_SURVEYS 保有 DEPUTY_ADMIN / 権限なし DEPUTY_ADMIN / 他テナント）に
 * HTTP レベルで固定する。管理権限者は MANAGE_SURVEYS を持つ DEPUTY_ADMIN（ADMIN を含む）。
 * 「不在と同一応答」は、存在しない ID を同じ URL 形で叩いた応答と status・error.code・error.message が
 * 一致することで確認する。</p>
 *
 * <ul>
 *   <li>AC-1: 非著者かつ管理権限なし（一般・権限なし DEPUTY_ADMIN）の一覧に他人の DRAFT が含まれない</li>
 *   <li>AC-2: 非著者かつ管理権限なしの DRAFT 詳細は不在と同一応答</li>
 *   <li>AC-4: 作成者本人と管理権限者（ADMIN / MANAGE_SURVEYS 保有 DEPUTY_ADMIN）は他人の DRAFT を一覧・詳細で見られる</li>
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
@DisplayName("CMP-261126-2258: アンケート下書きは作成者と管理権限者のみ（権限別 IT）")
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
    /** MANAGE_SURVEYS を権限グループ経由で持つ DEPUTY_ADMIN（管理権限者）。 */
    private Long deputyWithPermId;
    /** MANAGE_SURVEYS を持たない DEPUTY_ADMIN（管理権限なし）。 */
    private Long deputyNoPermId;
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
        deputyWithPermId = insertUser("svdraft-deputy-perm@example.com");
        deputyNoPermId = insertUser("svdraft-deputy-noperm@example.com");
        outsiderAdminId = insertUser("svdraft-outsider-admin@example.com");
        orgAuthorId = insertUser("svdraft-org-author@example.com");
        orgMemberId = insertUser("svdraft-org-member@example.com");
        orgAdminId = insertUser("svdraft-org-admin@example.com");

        for (Long u : List.of(authorId, memberId, adminId)) {
            MembershipTestHelper.insertMembership(em, u, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamAId, null);
        for (Long u : List.of(deputyWithPermId, deputyNoPermId)) {
            MembershipTestHelper.insertMembership(em, u, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, u, "DEPUTY_ADMIN", teamAId, null);
        }
        MembershipTestHelper.grantTeamDeputyPermission(em, deputyWithPermId, teamAId, "MANAGE_SURVEYS");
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
        @DisplayName("AC-1: MANAGE_SURVEYS を持たない DEPUTY_ADMIN の一覧には他人の DRAFT は含まれない")
        void ac1_deputyWithoutPermissionDoesNotSeeDraft() throws Exception {
            assertThat(listIds(deputyNoPermId, "/api/v1/teams/{s}/surveys", TEAM_A_SLUG))
                    .contains(publishedA).doesNotContain(draftA);
        }

        @Test
        @DisplayName("AC-4: ADMIN は他人の DRAFT を一覧で見られる")
        void ac4_adminSeesOthersDraft() throws Exception {
            assertThat(listIds(adminId, "/api/v1/teams/{s}/surveys", TEAM_A_SLUG))
                    .contains(publishedA, draftA);
        }

        @Test
        @DisplayName("AC-4: MANAGE_SURVEYS を持つ DEPUTY_ADMIN は他人の DRAFT を一覧で見られる")
        void ac4_deputyWithPermissionSeesOthersDraft() throws Exception {
            assertThat(listIds(deputyWithPermId, "/api/v1/teams/{s}/surveys", TEAM_A_SLUG))
                    .contains(publishedA, draftA);
        }

        @Test
        @DisplayName("AC-4: 作成者本人は自分の DRAFT を一覧で見られる")
        void ac4_authorSeesOwnDraft() throws Exception {
            assertThat(listIds(authorId, "/api/v1/teams/{s}/surveys", TEAM_A_SLUG))
                    .contains(publishedA, draftA);
        }

        @Test
        @DisplayName("AC-1/AC-4: status=DRAFT で絞っても管理権限なしには他人の DRAFT が出ず、管理権限者・作成者には出る")
        void ac1_statusFilterDraftIsEmptyForNonAuthor() throws Exception {
            assertThat(listIds(deputyNoPermId, "/api/v1/teams/{s}/surveys?status=DRAFT", TEAM_A_SLUG)).isEmpty();
            assertThat(listIds(memberId, "/api/v1/teams/{s}/surveys?status=DRAFT", TEAM_A_SLUG)).isEmpty();
            assertThat(listIds(adminId, "/api/v1/teams/{s}/surveys?status=DRAFT", TEAM_A_SLUG))
                    .containsExactly(draftA);
            assertThat(listIds(deputyWithPermId, "/api/v1/teams/{s}/surveys?status=DRAFT", TEAM_A_SLUG))
                    .containsExactly(draftA);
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
        @DisplayName("AC-10: 組織スコープの一覧も同様（一般メンバーには出ず、組織 ADMIN・作成者には出る）")
        void ac10_orgScopeList() throws Exception {
            assertThat(listIds(orgMemberId, "/api/v1/organizations/{s}/surveys", ORG_O_SLUG))
                    .contains(publishedOrg).doesNotContain(draftOrg);
            assertThat(listIds(orgAdminId, "/api/v1/organizations/{s}/surveys", ORG_O_SLUG))
                    .contains(publishedOrg, draftOrg);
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
        @DisplayName("統計の下書き件数は見える下書きだけ数える（管理権限なしに件数から他人の下書きの存在を推測させない）")
        void stats_countsOnlyOwnDrafts() throws Exception {
            setAuth(memberId);
            mockMvc.perform(get("/api/v1/teams/{s}/surveys/stats", TEAM_A_SLUG))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.draft").value(0))
                    .andExpect(jsonPath("$.data.total").value(1));
            setAuth(adminId);
            mockMvc.perform(get("/api/v1/teams/{s}/surveys/stats", TEAM_A_SLUG))
                    .andExpect(jsonPath("$.data.draft").value(1))
                    .andExpect(jsonPath("$.data.total").value(2));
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
        @DisplayName("AC-2: MANAGE_SURVEYS を持たない DEPUTY_ADMIN が他人の DRAFT 詳細を取ると不在と同一応答")
        void ac2_deputyWithoutPermissionGetsAbsentResponse() throws Exception {
            assertSameAsAbsent(deputyNoPermId, id -> get("/api/v1/teams/{s}/surveys/{id}", TEAM_A_SLUG, id), draftA);
        }

        @Test
        @DisplayName("AC-4: ADMIN と MANAGE_SURVEYS 保有 DEPUTY_ADMIN は他人の DRAFT 詳細を取得できる")
        void ac4_managersSeeOthersDraftDetail() throws Exception {
            for (Long u : List.of(adminId, deputyWithPermId)) {
                setAuth(u);
                mockMvc.perform(get("/api/v1/teams/{s}/surveys/{id}", TEAM_A_SLUG, draftA))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.id").value(draftA));
            }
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
            for (Long u : List.of(memberId, adminId, deputyNoPermId, deputyWithPermId)) {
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
        @DisplayName("AC-10: 組織スコープの DRAFT 詳細は、管理権限なし（子チーム所属者・組織一般メンバー）は不在と同一応答、組織 ADMIN・作成者は取得できる")
        void ac10_orgDraftDetail() throws Exception {
            assertSameAsAbsent(memberId, id -> get("/api/v1/organizations/{s}/surveys/{id}", ORG_O_SLUG, id), draftOrg);
            assertSameAsAbsent(orgMemberId, id -> get("/api/v1/organizations/{s}/surveys/{id}", ORG_O_SLUG, id), draftOrg);
            setAuth(orgAdminId);
            mockMvc.perform(get("/api/v1/organizations/{s}/surveys/{id}", ORG_O_SLUG, draftOrg))
                    .andExpect(status().isOk());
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
        @DisplayName("AC-9: 結果取得は管理権限なしの非著者に不在と同一応答、管理権限者には不在応答でない")
        void results() throws Exception {
            for (Long u : List.of(memberId, deputyNoPermId)) {
                assertSameAsAbsent(u, id -> get("/api/v1/surveys/{id}/results", id), draftA);
            }
            for (Long u : List.of(adminId, deputyWithPermId)) {
                assertNotAbsent(u, id -> get("/api/v1/surveys/{id}/results", id), draftA);
            }
        }

        @Test
        @DisplayName("AC-9: 作成者本人は自分の DRAFT の結果を取得できる（回帰）")
        void results_author() throws Exception {
            setAuth(authorId);
            mockMvc.perform(get("/api/v1/surveys/{id}/results", draftA)).andExpect(status().isOk());
        }

        @Test
        @DisplayName("AC-9: 結果 CSV は管理権限なしに不在と同一応答、管理権限者には不在応答でない")
        void csv() throws Exception {
            assertSameAsAbsent(deputyNoPermId,
                    id -> get("/api/v1/teams/{s}/surveys/{id}/results/export", TEAM_A_SLUG, id), draftA);
            assertSameAsAbsent(memberId,
                    id -> get("/api/v1/teams/{s}/surveys/{id}/results/export", TEAM_A_SLUG, id), draftA);
            assertNotAbsent(adminId,
                    id -> get("/api/v1/teams/{s}/surveys/{id}/results/export", TEAM_A_SLUG, id), draftA);
            assertNotAbsent(deputyWithPermId,
                    id -> get("/api/v1/teams/{s}/surveys/{id}/results/export", TEAM_A_SLUG, id), draftA);
        }

        @Test
        @DisplayName("AC-9: 回答者一覧・個別回答・チーム別内訳も不在と同一応答")
        void respondentsAndResponses() throws Exception {
            for (Long u : List.of(memberId, deputyNoPermId)) {
                assertSameAsAbsent(u,
                        id -> get("/api/v1/teams/{s}/surveys/{id}/respondents", TEAM_A_SLUG, id), draftA);
                assertSameAsAbsent(u, id -> get("/api/v1/surveys/{id}/responses/{u}", id, authorId), draftA);
                assertSameAsAbsent(u, id -> get("/api/v1/surveys/{id}/results/team-breakdown", id), draftA);
            }
            assertNotAbsent(adminId,
                    id -> get("/api/v1/teams/{s}/surveys/{id}/respondents", TEAM_A_SLUG, id), draftA);
            assertNotAbsent(deputyWithPermId,
                    id -> get("/api/v1/teams/{s}/surveys/{id}/respondents", TEAM_A_SLUG, id), draftA);
        }

        @Test
        @DisplayName("AC-9: 回答送信は非著者に不在と同一応答（従来の 409 INVALID_SURVEY_STATUS を返さない）")
        void submitResponse() throws Exception {
            assertSameAsAbsent(memberId, id -> post("/api/v1/surveys/{id}/responses", id)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"answers\":[]}"), draftA);
        }

        @Test
        @DisplayName("AC-9: シリーズ比較は管理権限なしには他人の DRAFT だけのシリーズを不在と同一応答にし、管理権限者には載る")
        void seriesComparison() throws Exception {
            insertSurvey("TEAM", teamAId, "SVDRAFT シリーズ下書き", SurveyStatus.DRAFT, authorId, "svdraft-series-only");
            insertSurvey("TEAM", teamAId, "SVDRAFT シリーズ公開", SurveyStatus.PUBLISHED, authorId, "svdraft-series-mix");
            Long mixDraft = insertSurvey("TEAM", teamAId, "SVDRAFT シリーズ混在下書き", SurveyStatus.DRAFT, authorId,
                    "svdraft-series-mix");
            em.flush();
            em.clear();

            // 下書きだけのシリーズ: 管理権限なしには不在（存在しないシリーズ）と同一応答
            setAuth(deputyNoPermId);
            MvcResult absent = mockMvc.perform(get("/api/v1/surveys/series/{s}/comparison", "no-such-series"))
                    .andReturn();
            MvcResult onlyDraft = mockMvc.perform(get("/api/v1/surveys/series/{s}/comparison", "svdraft-series-only"))
                    .andReturn();
            assertThat(summary(onlyDraft)).isEqualTo(summary(absent));
            assertThat(onlyDraft.getResponse().getStatus()).isEqualTo(404);

            // 管理権限者（ADMIN）の比較には他人の DRAFT も載る
            setAuth(adminId);
            MvcResult mixed = mockMvc.perform(get("/api/v1/surveys/series/{s}/comparison", "svdraft-series-mix"))
                    .andExpect(status().isOk()).andReturn();
            assertThat(mixed.getResponse().getContentAsString(StandardCharsets.UTF_8))
                    .contains("SVDRAFT シリーズ公開")
                    .contains("SVDRAFT シリーズ混在下書き");
            assertThat(mixDraft).isNotNull();
            // 管理権限者には下書きだけのシリーズも不在応答でない
            MvcResult onlyDraftAdmin = mockMvc.perform(get("/api/v1/surveys/series/{s}/comparison",
                    "svdraft-series-only")).andReturn();
            assertThat(summary(onlyDraftAdmin)).isNotEqualTo(summary(absent));
        }

        @Test
        @DisplayName("AC-9: 管理操作（更新・公開・削除・複製）も他人の DRAFT は管理権限なしに不在と同一応答、管理権限者は不在応答でない")
        void manageOperations() throws Exception {
            assertNotAbsent(adminId, id -> patch("/api/v1/teams/{s}/surveys/{id}", TEAM_A_SLUG, id)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"x\"}"), draftA);
            assertNotAbsent(deputyWithPermId, id -> post("/api/v1/surveys/{id}/remind", id), draftA);
            assertSameAsAbsent(deputyNoPermId, id -> patch("/api/v1/teams/{s}/surveys/{id}", TEAM_A_SLUG, id)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"x\"}"), draftA);
            assertSameAsAbsent(deputyNoPermId,
                    id -> post("/api/v1/teams/{s}/surveys/{id}/publish", TEAM_A_SLUG, id), draftA);
            assertSameAsAbsent(deputyNoPermId,
                    id -> post("/api/v1/teams/{s}/surveys/{id}/duplicate", TEAM_A_SLUG, id), draftA);
            assertSameAsAbsent(deputyNoPermId,
                    id -> org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                            .delete("/api/v1/teams/{s}/surveys/{id}", TEAM_A_SLUG, id), draftA);
            assertSameAsAbsent(deputyNoPermId, id -> post("/api/v1/surveys/{id}/remind", id), draftA);
            assertSameAsAbsent(deputyNoPermId, id -> post("/api/v1/surveys/{id}/targets", id)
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

    /** 管理権限者への応答は、存在しない ID への応答（不在応答）と一致しない（下書きが見えている）。 */
    private void assertNotAbsent(Long userId, Function<Long, MockHttpServletRequestBuilder> request, Long targetId)
            throws Exception {
        setAuth(userId);
        MvcResult absent = mockMvc.perform(request.apply(MISSING_ID)).andReturn();
        MvcResult actual = mockMvc.perform(request.apply(targetId)).andReturn();
        assertThat(summary(actual)).as("管理権限者には他人の下書きが不在扱いにならないこと")
                .isNotEqualTo(summary(absent));
    }

    private String summary(MvcResult r) throws Exception {
        if (r.getResponse().getStatus() < 400) {
            // 成功応答（CSV など JSON でない本文を含む）は本文を解釈せず、状態だけで比較する
            return r.getResponse().getStatus() + "||";
        }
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
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'SVDRAFT', 'テスト', 'SVDRAFT テスト', 'ACTIVE', "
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
