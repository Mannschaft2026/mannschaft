package com.mannschaft.app.survey;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.survey.entity.SurveyEntity;
import com.mannschaft.app.survey.entity.SurveyQuestionEntity;
import com.mannschaft.app.survey.entity.SurveyResponseEntity;
import com.mannschaft.app.survey.entity.SurveyResultViewerEntity;
import com.mannschaft.app.survey.entity.SurveyTargetEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * 名無しさん第1弾（CMP-261222-2300）試練: アンケート回答者の匿名化（red 先行）。
 *
 * <p>正本: {@code .claude/campaigns/2026-12-24-nanashi-gungi.md}（AC12・AC13〔改訂2で置換〕・AC24・AC25）。
 * アンケートの名前は姓名（FULL_NAME）のまま。</p>
 *
 * <h3>固定する応答の契約</h3>
 * <ul>
 *   <li>回答者一覧 {@code /respondents}: 名無しの行は {@code anonymous=true}、{@code userId / fullName / avatarUrl} は null。
 *       各行に userId に依存しない不透明な行キー {@code rowKey}（応答内で一意）を付ける。</li>
 *   <li>行数は閲覧者の権限で決まり、users を引けるか（退会受付中・物理削除済み）に左右されない。</li>
 *   <li>名無し対象者の個別回答 {@code /responses/{userId}} は、管理者・作成者・結果閲覧者にも未回答者と同じ 404
 *       （ステータス・エラーコードまで一致）。匿名アンケートの 403 は維持。</li>
 *   <li>CSV の回答者列は名無しの人の姓名を出さない。</li>
 * </ul>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("名無しさん第1弾 試練: アンケート回答者の匿名化契約（CMP-261222-2300）")
class SurveyNanashiRespondentContractIT extends AbstractMySqlIntegrationTest {

    private static final long ORPHAN_USER_ID = 987_650_301L;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private String nonce;
    private String teamSlug;
    private Long teamId;
    private Long adminId;
    private Long creatorId;
    private Long viewerId;
    private final List<Long> namedMembers = new ArrayList<>();
    private final java.util.Map<Long, String> lastNames = new java.util.HashMap<>();
    private Long leftId;
    private Long roleOnlyAdminId;
    private Long withdrawnId;
    private Long surveyId;
    private Long questionId;

    @BeforeEach
    void setUp() {
        nonce = UUID.randomUUID().toString().substring(0, 8);
        teamSlug = "nnsv-" + nonce;
        teamId = insertTeam("名無しアンケート", teamSlug);
        adminId = user("管理者");
        creatorId = user("作成者");
        viewerId = user("結果閲覧者");
        member(adminId, ScopeType.TEAM, teamId);
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
        member(creatorId, ScopeType.TEAM, teamId);
        member(viewerId, ScopeType.TEAM, teamId);
        for (int i = 0; i < 4; i++) {
            Long m = user("在籍者" + i);
            member(m, ScopeType.TEAM, teamId);
            namedMembers.add(m);
        }
        leftId = user("脱退者");
        member(leftId, ScopeType.TEAM, teamId);
        leave(leftId, "TEAM", teamId);
        roleOnlyAdminId = user("ロールだけ元管理者");
        MembershipTestHelper.insertUserRole(em, roleOnlyAdminId, "ADMIN", teamId, null);
        withdrawnId = user("退会受付中");
        member(withdrawnId, ScopeType.TEAM, teamId);
        em.flush();

        surveyId = survey("TEAM", teamId, false);
        questionId = question(surveyId);
        persist(SurveyResultViewerEntity.builder().surveyId(surveyId).userId(viewerId).build());
        List<Long> targets = new ArrayList<>(namedMembers);
        targets.addAll(List.of(leftId, roleOnlyAdminId, withdrawnId, ORPHAN_USER_ID));
        for (Long t : targets) {
            persist(SurveyTargetEntity.builder().surveyId(surveyId).userId(t).build());
        }
        for (Long m : namedMembers) {
            respond(surveyId, questionId, m);
        }
        respond(surveyId, questionId, leftId);
        em.createNativeQuery("UPDATE users SET deleted_at = NOW() WHERE id = :id")
                .setParameter("id", withdrawnId).executeUpdate();
        em.flush();
        em.clear();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Nested
    @DisplayName("AC2/AC13 回答者一覧")
    class Respondents {

        @Test
        @DisplayName("AC13: 全件閲覧権限（管理者）は母集団の人数ぶん行が出る（退会受付中・物理削除済みも名無しの行として数える）")
        void AC13_全件閲覧は母集団の人数() throws Exception {
            JsonNode rows = respondents(adminId);
            assertThat(rows.size()).as("母集団 = 在籍4 + 脱退 + ロールだけ + 退会受付中 + 孤児 = 8").isEqualTo(8);
        }

        @Test
        @DisplayName("AC2/AC13: 名無しの行は anonymous=true で userId・姓名・アバターなし、回答状態は今と同じ、行キーは一意")
        void AC2_名無しの行の形() throws Exception {
            String body = raw("/api/v1/teams/" + teamSlug + "/surveys/" + surveyId + "/respondents", adminId);
            JsonNode rows = objectMapper.readTree(body).path("data");
            int anonymous = 0;
            int anonymousResponded = 0;
            Set<String> rowKeys = new HashSet<>();
            for (JsonNode row : rows) {
                assertThat(row.path("rowKey").isMissingNode() || row.path("rowKey").isNull())
                        .as("各行に userId に依存しない rowKey: %s", row).isFalse();
                rowKeys.add(row.path("rowKey").asText());
                if (row.path("anonymous").asBoolean(false)) {
                    anonymous++;
                    assertThat(absent(row.path("userId"))).as("名無しの行の userId は null: %s", row).isTrue();
                    assertThat(absent(row.path("fullName"))).isTrue();
                    assertThat(absent(row.path("avatarUrl"))).isTrue();
                    if (row.path("hasResponded").asBoolean()) {
                        anonymousResponded++;
                    }
                } else {
                    assertThat(namedMembers).contains(row.path("userId").asLong());
                }
            }
            assertThat(anonymous).as("脱退・ロールだけ・退会受付中・孤児の4行が名無し").isEqualTo(4);
            assertThat(anonymousResponded).as("回答済みの脱退者の回答状態は保たれる").isEqualTo(1);
            assertThat(rowKeys).as("行キーは応答内で一意").hasSize(rows.size());
            for (Long u : List.of(leftId, roleOnlyAdminId, withdrawnId)) {
                assertThat(body).doesNotContain(lastName(u));
            }
        }

        @Test
        @DisplayName("AC13: 未回答者の閲覧権限のみ（一般メンバー・ALL_MEMBERS）は、未回答の人数（名無し対象者を含む）")
        void AC13_未回答者のみ閲覧() throws Exception {
            JsonNode rows = respondents(namedMembers.get(0));
            assertThat(rows.size()).as("未回答 = ロールだけ + 退会受付中 + 孤児 = 3").isEqualTo(3);
            for (JsonNode row : rows) {
                assertThat(row.path("anonymous").asBoolean(false)).as("未回答者は全員名無し: %s", row).isTrue();
                assertThat(absent(row.path("userId"))).isTrue();
            }
        }
    }

    @Nested
    @DisplayName("AC12 個別回答")
    class ResponseByUser {

        @Test
        @DisplayName("AC12: 名無し対象者の個別回答は管理者・作成者・結果閲覧者にも未回答者と同じ 404（エラーコードまで一致）")
        void AC12_名無し対象者は未回答者と同じ404() throws Exception {
            for (Long actor : List.of(adminId, creatorId, viewerId)) {
                JsonNode hidden = summarize("/api/v1/surveys/" + surveyId + "/responses/" + leftId, actor);
                JsonNode notResponded = summarize(
                        "/api/v1/surveys/" + surveyId + "/responses/" + roleOnlyAdminId, actor);
                assertThat(notResponded.path("status").asInt()).isEqualTo(404);
                assertThat(hidden).as("actor=%s: 名無しの回答者は未回答者と区別できない", actor).isEqualTo(notResponded);
            }
        }

        @Test
        @DisplayName("回帰: 在籍者の個別回答は今と同じく取得でき、匿名アンケートは 403 のまま")
        void 回帰_在籍者は取得でき匿名アンケートは403() throws Exception {
            JsonNode ok = summarize("/api/v1/surveys/" + surveyId + "/responses/" + namedMembers.get(0), adminId);
            assertThat(ok.path("status").asInt()).isEqualTo(200);

            Long anonymousSurvey = survey("TEAM", teamId, true);
            em.flush();
            JsonNode forbidden = summarize(
                    "/api/v1/surveys/" + anonymousSurvey + "/responses/" + namedMembers.get(0), adminId);
            assertThat(forbidden.path("status").asInt()).isEqualTo(403);
        }
    }

    @Test
    @DisplayName("AC24: CSV の回答者列に名無し対象者の姓名が出ない（在籍者の姓名は出る）")
    void AC24_CSVの回答者列() throws Exception {
        String csv = raw("/api/v1/teams/" + teamSlug + "/surveys/" + surveyId + "/results/export", adminId);
        assertThat(csv).as("5名以上回答で詳細行が出る前提").contains(lastName(namedMembers.get(0)));
        assertThat(csv).as("脱退者の姓名は出ない").doesNotContain(lastName(leftId));
    }

    @Test
    @DisplayName("AC25: 組織のアンケートで、配下参加チームの在籍者は本名、チームを抜けると名無し")
    void AC25_組織アンケートの配下チーム在籍() throws Exception {
        String orgSlug = "nnsvo-" + nonce;
        Long orgId = insertOrganization("名無しアンケート組織", orgSlug);
        Long orgAdmin = user("組織管理者");
        member(orgAdmin, ScopeType.ORGANIZATION, orgId);
        MembershipTestHelper.insertUserRole(em, orgAdmin, "ADMIN", null, orgId);
        em.createNativeQuery("INSERT INTO team_org_memberships (team_id, organization_id, status, invited_at, "
                        + "created_at) VALUES (:t, :o, 'ACTIVE', NOW(), NOW())")
                .setParameter("t", teamId).setParameter("o", orgId).executeUpdate();
        Long child = namedMembers.get(1);
        Long orgSurvey = survey("ORGANIZATION", orgId, false);
        persist(SurveyTargetEntity.builder().surveyId(orgSurvey).userId(child).build());
        em.flush();
        em.clear();
        String url = "/api/v1/organizations/" + orgSlug + "/surveys/" + orgSurvey + "/respondents";
        JsonNode before = objectMapper.readTree(raw(url, orgAdmin)).path("data");
        assertThat(before.size()).isEqualTo(1);
        assertThat(before.get(0).path("anonymous").isBoolean()).as("在籍の行も anonymous=false を明示").isTrue();
        assertThat(before.get(0).path("anonymous").asBoolean()).isFalse();
        assertThat(before.get(0).path("userId").asLong()).isEqualTo(child);

        leave(child, "TEAM", teamId);
        em.flush();
        em.clear();
        JsonNode after = objectMapper.readTree(raw(url, orgAdmin)).path("data");
        assertThat(after.size()).isEqualTo(1);
        assertThat(after.get(0).path("anonymous").asBoolean(false)).isTrue();
        assertThat(absent(after.get(0).path("userId"))).isTrue();
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private JsonNode respondents(Long viewer) throws Exception {
        return objectMapper.readTree(raw("/api/v1/teams/" + teamSlug + "/surveys/" + surveyId + "/respondents",
                viewer)).path("data");
    }

    private String raw(String url, Long viewer) throws Exception {
        as(viewer);
        MockHttpServletResponse res = mockMvc.perform(get(url)).andReturn().getResponse();
        String body = res.getContentAsString(StandardCharsets.UTF_8);
        assertThat(res.getStatus()).as("GET %s の応答: %s", url, body).isEqualTo(200);
        return body;
    }

    private JsonNode summarize(String url, Long viewer) throws Exception {
        as(viewer);
        MockHttpServletResponse res = mockMvc.perform(get(url)).andReturn().getResponse();
        String body = res.getContentAsString(StandardCharsets.UTF_8);
        JsonNode root = body.isBlank() ? objectMapper.createObjectNode() : objectMapper.readTree(body);
        var node = objectMapper.createObjectNode();
        node.put("status", res.getStatus());
        node.put("code", root.path("error").path("code").asText(null));
        node.put("message", root.path("error").path("message").asText(null));
        return node;
    }

    private void as(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private static boolean absent(JsonNode node) {
        return node.isMissingNode() || node.isNull();
    }

    private Long survey(String scopeType, Long scopeId, boolean anonymous) {
        SurveyEntity entity = SurveyEntity.builder().scopeType(scopeType).scopeId(scopeId).title("名無し試練")
                .status(SurveyStatus.PUBLISHED).isAnonymous(anonymous).distributionMode(DistributionMode.TARGETED)
                .unrespondedVisibility(UnrespondedVisibility.ALL_MEMBERS).createdBy(creatorId).build();
        persist(entity);
        return entity.getId();
    }

    private Long question(Long survey) {
        SurveyQuestionEntity entity = SurveyQuestionEntity.builder().surveyId(survey)
                .questionType(QuestionType.FREE_TEXT).questionText("名無し設問").isRequired(false).displayOrder(0)
                .build();
        persist(entity);
        return entity.getId();
    }

    private void respond(Long survey, Long question, Long user) {
        persist(SurveyResponseEntity.builder().surveyId(survey).questionId(question).userId(user)
                .textResponse("回答-" + user).build());
    }

    private void persist(Object entity) {
        em.persist(entity);
        em.flush();
    }

    private String lastName(Long userId) {
        return lastNames.get(userId);
    }

    private Long user(String label) {
        String last = "名無SV" + label + nonce;
        com.mannschaft.app.auth.entity.UserEntity entity = com.mannschaft.app.auth.entity.UserEntity.builder()
                .email("nnsv-" + UUID.randomUUID() + "@example.com").lastName(last).firstName("太郎")
                .displayName("名無SV表示" + label).status(com.mannschaft.app.auth.entity.UserEntity.UserStatus.ACTIVE)
                .isSearchable(false).locale("ja").timezone("Asia/Tokyo").build();
        em.persist(entity);
        em.flush();
        lastNames.put(entity.getId(), last);
        return entity.getId();
    }

    private void member(Long userId, ScopeType scopeType, Long scopeId) {
        MembershipTestHelper.insertMembership(em, userId, scopeType, scopeId, RoleKind.MEMBER);
    }

    private void leave(Long userId, String scopeType, Long scopeId) {
        em.createNativeQuery("UPDATE memberships SET left_at = NOW(), leave_reason = 'SELF' "
                        + "WHERE user_id = :u AND scope_type = :t AND scope_id = :s AND left_at IS NULL")
                .setParameter("u", userId).setParameter("t", scopeType).setParameter("s", scopeId).executeUpdate();
    }

    private Long insertTeam(String name, String slug) {
        em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                        + "created_at, updated_at) VALUES (:name, 'PUBLIC', 1, 0, 0, :slug, NOW(), NOW())")
                .setParameter("name", name).setParameter("slug", slug).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }

    private Long insertOrganization(String name, String slug) {
        em.createNativeQuery("INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                        + "supporter_enabled, version, slug, created_at, updated_at) "
                        + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, :slug, NOW(), NOW())")
                .setParameter("name", name).setParameter("slug", slug).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }
}
