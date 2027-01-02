package com.mannschaft.app.bulletin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.bulletin.entity.BulletinArchiveFolderEntity;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinArchiveFolderRepository;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.survey.SurveyStatus;
import com.mannschaft.app.survey.entity.SurveyEntity;
import com.mannschaft.app.survey.repository.SurveyRepository;
import jakarta.persistence.EntityManager;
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
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261126-2258 試練（論点3）: 下書き中にできたアンケート専用の掲示板スレッドは削除せず、
 * 親アンケートが下書きの間は、作成者本人と管理権限者（ADMIN / MANAGE_SURVEYS を持つ DEPUTY_ADMIN）以外に
 * 一覧・詳細・返信から隠す（MC-261201-1917 回答 (a)）。
 *
 * <ul>
 *   <li>AC-8: 一覧から隠れる / 詳細・返信は不在と同一応答 / 親が公開されたら見える / 作成者は見える（回帰）</li>
 *   <li>AC-7: 除外は DB 側（ページング総数が正しい）</li>
 *   <li>AC-5: 他テナントは不在と同一応答</li>
 * </ul>
 *
 * <p>全文検索（MATCH AGAINST）は InnoDB の FULLTEXT がコミット後にしか索引に載らないため、
 * テストトランザクション内では検証できない。検索の述語は一覧と同一の SQL 断片を共有する。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261126-2258: アンケート専用スレッドは親が下書きの間は作成者と管理権限者のみ（権限別 IT）")
class BulletinSurveyDraftThreadVisibilityIT extends AbstractMySqlIntegrationTest {

    private static final long MISSING_ID = 999_999_999L;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private BulletinThreadRepository threadRepository;
    @Autowired private BulletinArchiveFolderRepository archiveFolderRepository;
    @Autowired private SurveyRepository surveyRepository;
    @PersistenceContext private EntityManager em;

    private Long teamAId;
    private Long teamBId;
    private Long authorId;
    private Long memberId;
    private Long adminId;
    private Long deputyWithPermId;
    private Long deputyNoPermId;
    private Long outsiderAdminId;

    private Long draftSurveyId;
    private Long publishedSurveyId;
    private Long draftSurveyThreadId;
    private Long publishedSurveyThreadId;
    private Long plainThreadId;

    @BeforeEach
    void setUp() {
        teamAId = insertTeam("BULDRAFT チームA", "buldraft-team-a");
        teamBId = insertTeam("BULDRAFT チームB", "buldraft-team-b");
        authorId = insertUser("buldraft-author@example.com");
        memberId = insertUser("buldraft-member@example.com");
        adminId = insertUser("buldraft-admin@example.com");
        deputyWithPermId = insertUser("buldraft-deputy-perm@example.com");
        deputyNoPermId = insertUser("buldraft-deputy-noperm@example.com");
        outsiderAdminId = insertUser("buldraft-outsider@example.com");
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

        draftSurveyId = insertSurvey("BULDRAFT 下書きアンケート", SurveyStatus.DRAFT);
        publishedSurveyId = insertSurvey("BULDRAFT 公開アンケート", SurveyStatus.PUBLISHED);
        draftSurveyThreadId = insertThread("BULDRAFT 下書きアンケートの掲示板", "SURVEY", draftSurveyId);
        publishedSurveyThreadId = insertThread("BULDRAFT 公開アンケートの掲示板", "SURVEY", publishedSurveyId);
        plainThreadId = insertThread("BULDRAFT 通常スレッド", null, null);
        em.flush();
        em.clear();
    }

    @Test
    @DisplayName("AC-8: 一覧から、親が下書きのアンケート専用スレッドは非著者かつ管理権限なし（一般メンバー・権限なし DEPUTY_ADMIN）に隠れる")
    void ac8_listHidesDraftSurveyThread() throws Exception {
        for (Long u : List.of(memberId, deputyNoPermId)) {
            assertThat(listIds(u, "/api/v1/teams/" + teamAId + "/bulletin/threads"))
                    .contains(plainThreadId, publishedSurveyThreadId)
                    .doesNotContain(draftSurveyThreadId);
        }
    }

    @Test
    @DisplayName("AC-4/AC-8: 作成者本人と管理権限者（ADMIN・MANAGE_SURVEYS 保有 DEPUTY_ADMIN）には下書きのアンケート専用スレッドが一覧・詳細・返信に見える")
    void ac8_authorAndManagersSeeDraftSurveyThread() throws Exception {
        for (Long u : List.of(authorId, adminId, deputyWithPermId)) {
            assertThat(listIds(u, "/api/v1/teams/" + teamAId + "/bulletin/threads"))
                    .contains(plainThreadId, publishedSurveyThreadId, draftSurveyThreadId);
            setAuth(u);
            mockMvc.perform(get("/api/v1/teams/{t}/bulletin/threads/{id}", teamAId, draftSurveyThreadId))
                    .andExpect(status().isOk());
            mockMvc.perform(get("/api/v1/teams/{t}/bulletin/threads/{id}/replies", teamAId, draftSurveyThreadId))
                    .andExpect(status().isOk());
        }
    }

    @Test
    @DisplayName("AC-7: 除外は DB 側。ページング総数が見えるスレッドだけで数えられる")
    void ac7_paginationTotalsExcludeHidden() throws Exception {
        setAuth(memberId);
        mockMvc.perform(get("/api/v1/teams/{t}/bulletin/threads?size=1", teamAId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.meta.total").value(2));
        for (Long u : List.of(authorId, adminId, deputyWithPermId)) {
            setAuth(u);
            mockMvc.perform(get("/api/v1/teams/{t}/bulletin/threads?size=1", teamAId))
                    .andExpect(jsonPath("$.meta.total").value(3));
        }
    }

    @Test
    @DisplayName("AC-8: 詳細（スコープ付き・グローバル）は非著者かつ管理権限なしに不在と同一応答")
    void ac8_detailIsAbsentForNonAuthor() throws Exception {
        for (Long u : List.of(memberId, deputyNoPermId)) {
            assertSameAsAbsent(u, id -> get("/api/v1/teams/{t}/bulletin/threads/{id}", teamAId, id),
                    draftSurveyThreadId);
            assertSameAsAbsent(u, id -> get("/api/v1/bulletin/threads/{id}", id), draftSurveyThreadId);
        }
    }

    @Test
    @DisplayName("AC-8: 返信の一覧・投稿は非著者かつ管理権限なしに不在と同一応答")
    void ac8_repliesAreAbsentForNonAuthor() throws Exception {
        for (Long u : List.of(memberId, deputyNoPermId)) {
            assertSameAsAbsent(u, id -> get("/api/v1/teams/{t}/bulletin/threads/{id}/replies", teamAId, id),
                    draftSurveyThreadId);
            assertSameAsAbsent(u, id -> post("/api/v1/teams/{t}/bulletin/threads/{id}/replies", teamAId, id)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"body\":\"返信\"}"), draftSurveyThreadId);
            assertSameAsAbsent(u, id -> get("/api/v1/bulletin/threads/{id}/replies", id), draftSurveyThreadId);
        }
    }

    @Test
    @DisplayName("AC-8: アンケート専用スレッド取得 EP（/surveys/{id}/thread）も非著者かつ管理権限なしには不在と同一応答、作成者・管理権限者は取得できる")
    void ac8_surveyThreadEndpoint() throws Exception {
        for (Long u : List.of(memberId, deputyNoPermId)) {
            assertSameAsAbsent(u, id -> get("/api/v1/surveys/{id}/thread", id), draftSurveyId);
        }
        for (Long u : List.of(authorId, adminId, deputyWithPermId)) {
            setAuth(u);
            mockMvc.perform(get("/api/v1/surveys/{id}/thread", draftSurveyId)).andExpect(status().isOk());
        }
    }

    @Test
    @DisplayName("AC-8: 親アンケートが公開されたらスレッドは一覧・詳細・返信に見える（削除されていない）")
    void ac8_visibleAfterPublish() throws Exception {
        SurveyEntity survey = surveyRepository.findById(draftSurveyId).orElseThrow();
        em.createQuery("UPDATE SurveyEntity s SET s.status = :st WHERE s.id = :id")
                .setParameter("st", SurveyStatus.PUBLISHED).setParameter("id", survey.getId()).executeUpdate();
        em.flush();
        em.clear();

        assertThat(listIds(memberId, "/api/v1/teams/" + teamAId + "/bulletin/threads"))
                .contains(draftSurveyThreadId);
        setAuth(memberId);
        mockMvc.perform(get("/api/v1/teams/{t}/bulletin/threads/{id}", teamAId, draftSurveyThreadId))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/teams/{t}/bulletin/threads/{id}/replies", teamAId, draftSurveyThreadId))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("AC-5: 他テナントは下書きの専用スレッドも公開済みのスレッドも不在と同一応答")
    void ac5_otherTenantAbsent() throws Exception {
        for (Long id : List.of(draftSurveyThreadId, publishedSurveyThreadId)) {
            assertSameAsAbsent(outsiderAdminId, x -> get("/api/v1/teams/{t}/bulletin/threads/{id}", teamBId, x), id);
            assertSameAsAbsent(outsiderAdminId, x -> get("/api/v1/teams/{t}/bulletin/threads/{id}", teamAId, x), id);
        }
    }

    @Test
    @DisplayName("SYSTEM_ADMIN（作成者でもスコープ役職者でもない）には、下書きの専用スレッドの詳細・/surveys/{id}/thread が不在と同一"
            + "（2026-12-02 マスター裁可: システム管理専用アカウントで通常作業をしない）")
    void systemAdminWithoutScopeRoleSeesDraftThreadAsAbsent() throws Exception {
        Long sysAdminId = insertUser("buldraft-sysadmin@example.com");
        MembershipTestHelper.insertUserRole(em, sysAdminId, "SYSTEM_ADMIN", null, null);
        em.flush();
        em.clear();
        assertSameAsAbsent(sysAdminId, id -> get("/api/v1/teams/{t}/bulletin/threads/{id}", teamAId, id),
                draftSurveyThreadId);
        assertSameAsAbsent(sysAdminId, id -> get("/api/v1/bulletin/threads/{id}", id), draftSurveyThreadId);
        assertSameAsAbsent(sysAdminId, id -> get("/api/v1/surveys/{id}/thread", id), draftSurveyId);
    }

    @Test
    @DisplayName("M-1: 一般メンバーの一括既読で隠しスレッドが件数に入らず既読化もされない")
    void readAll_memberDoesNotCountOrMarkHiddenThread() throws Exception {
        setAuth(memberId);
        mockMvc.perform(post("/api/v1/bulletin/threads/read-all")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scopeType\":\"TEAM\",\"scopeId\":" + teamAId + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.markedCount").value(2));
        em.flush();
        em.clear();
        assertThat(readThreadIdsOf(memberId))
                .contains(plainThreadId, publishedSurveyThreadId)
                .doesNotContain(draftSurveyThreadId);
        assertThat(threadRepository.findById(plainThreadId).orElseThrow().getReadCount()).isEqualTo(1);
        assertThat(threadRepository.findById(publishedSurveyThreadId).orElseThrow().getReadCount()).isEqualTo(1);
        assertThat(threadRepository.findById(draftSurveyThreadId).orElseThrow().getReadCount()).isZero();
        mockMvc.perform(post("/api/v1/bulletin/threads/read-all")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scopeType\":\"TEAM\",\"scopeId\":" + teamAId + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.markedCount").value(0));
        em.flush();
        em.clear();
        assertThat(threadRepository.findById(plainThreadId).orElseThrow().getReadCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("M-1: 管理権限者の一括既読は下書きの専用スレッドも件数に含めて既読化する（回帰）")
    void readAll_adminMarksDraftThread() throws Exception {
        setAuth(adminId);
        mockMvc.perform(post("/api/v1/bulletin/threads/read-all")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scopeType\":\"TEAM\",\"scopeId\":" + teamAId + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.markedCount").value(3));
        em.flush();
        em.clear();
        assertThat(readThreadIdsOf(adminId)).contains(draftSurveyThreadId);
    }

    @Test
    @DisplayName("L-3: 保管庫フォルダツリーの件数（フォルダ別・未分類）は、親が下書きで隠れるスレッドを一般メンバーには数えず、管理権限者には数える")
    void archiveFolderCountsExcludeHiddenThreads() throws Exception {
        UUID folderId = insertArchiveFolder("BULDRAFT フォルダ");
        Long secondDraftSurveyId = insertSurvey("BULDRAFT 下書きアンケート2", SurveyStatus.DRAFT);
        Long unfiledDraftThreadId = insertThread("BULDRAFT 下書き2の掲示板", "SURVEY", secondDraftSurveyId);
        em.flush();
        archive(draftSurveyThreadId, folderId);
        archive(plainThreadId, folderId);
        archive(unfiledDraftThreadId, null);
        archive(publishedSurveyThreadId, null);
        em.flush();
        em.clear();

        for (Long u : List.of(memberId, deputyNoPermId)) {
            JsonNode tree = folderTree(u);
            assertThat(tree.path("data").get(0).path("threadCount").asInt()).as("一般メンバーのフォルダ件数").isEqualTo(1);
            assertThat(tree.path("meta").path("unfiledThreadCount").asLong()).as("一般メンバーの未分類件数").isEqualTo(1);
        }
        for (Long u : List.of(authorId, adminId, deputyWithPermId)) {
            JsonNode tree = folderTree(u);
            assertThat(tree.path("data").get(0).path("threadCount").asInt()).as("作成者・管理権限者のフォルダ件数").isEqualTo(2);
            assertThat(tree.path("meta").path("unfiledThreadCount").asLong()).as("作成者・管理権限者の未分類件数").isEqualTo(2);
        }
    }

    // ─── ヘルパー ───

    private JsonNode folderTree(Long userId) throws Exception {
        setAuth(userId);
        String body = mockMvc.perform(get("/api/v1/teams/{t}/bulletin/archive/folders", teamAId))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body);
    }

    private UUID insertArchiveFolder(String name) {
        return archiveFolderRepository.save(BulletinArchiveFolderEntity.builder()
                .scopeType(com.mannschaft.app.bulletin.ScopeType.TEAM).scopeId(teamAId)
                .name(name).createdBy(adminId).build()).getId();
    }

    private void archive(Long threadId, UUID folderId) {
        BulletinThreadEntity thread = threadRepository.findById(threadId).orElseThrow();
        thread.archive();
        thread.assignArchiveFolder(folderId);
        threadRepository.save(thread);
    }

    private List<Long> readThreadIdsOf(Long userId) {
        List<Long> ids = new ArrayList<>();
        for (Object o : em.createNativeQuery("SELECT thread_id FROM bulletin_read_status WHERE user_id = :u")
                .setParameter("u", userId).getResultList()) {
            ids.add(((Number) o).longValue());
        }
        return ids;
    }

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

    private List<Long> listIds(Long userId, String url) throws Exception {
        setAuth(userId);
        String body = mockMvc.perform(get(url + "?size=100"))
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

    private Long insertSurvey(String title, SurveyStatus status) {
        return surveyRepository.save(SurveyEntity.builder()
                .scopeType("TEAM").scopeId(teamAId).title(title).status(status).createdBy(authorId).build()).getId();
    }

    private Long insertThread(String title, String sourceType, Long sourceId) {
        return threadRepository.save(BulletinThreadEntity.builder()
                .scopeType(com.mannschaft.app.bulletin.ScopeType.TEAM)
                .scopeId(teamAId)
                .authorId(sourceType == null ? authorId : null)
                .title(title)
                .body("本文")
                .priority(Priority.INFO)
                .readTrackingMode(ReadTrackingMode.INDIVIDUAL)
                .sourceType(sourceType)
                .sourceId(sourceId)
                .build()).getId();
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
                                + "VALUES (:email, :emailLookup, 'BULDRAFT', 'テスト', 'BULDRAFT テスト', 'ACTIVE', "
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
}
