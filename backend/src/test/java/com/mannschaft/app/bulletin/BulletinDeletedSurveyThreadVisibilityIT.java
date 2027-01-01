package com.mannschaft.app.bulletin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.bulletin.entity.BulletinArchiveFolderEntity;
import com.mannschaft.app.bulletin.entity.BulletinReplyEntity;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinArchiveFolderRepository;
import com.mannschaft.app.bulletin.repository.BulletinReplyRepository;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.bulletin.service.SurveyBulletinThreadService;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.dashboard.service.ScopeWidgetSummaryService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.survey.SurveyStatus;
import com.mannschaft.app.survey.entity.SurveyEntity;
import com.mannschaft.app.survey.repository.SurveyRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 削除されたアンケートの専用スレッドの可視性（F05.1 §6.10）。チームと組織の両方で確かめる。
 *
 * <ul>
 *   <li>下書きのまま削除 → 作成者・管理者・SYSTEM_ADMIN を含む全員から隠す（単件は不在と同一の応答）</li>
 *   <li>公開後に削除 → スレッドは残し、メンバーに見えたまま</li>
 * </ul>
 *
 * <p>全文検索・横断検索は索引がコミット後にしか載らないため {@code GlobalSearchThreadVisibilityIT}、
 * お知らせは {@code AnnouncementBulletinSurveyThreadSourcePublicationIT} で確かめる。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("F05.1 §6.10: 削除されたアンケートの専用スレッドの可視性（IT）")
class BulletinDeletedSurveyThreadVisibilityIT extends AbstractMySqlIntegrationTest {

    private static final long MISSING_ID = 999_999_999L;
    private static final String HIDDEN_TITLE = "BULDEL 未公開題名";
    private static final String KEPT_TITLE = "BULDEL 公開後削除題名";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private BulletinThreadRepository threadRepository;
    @Autowired private BulletinReplyRepository replyRepository;
    @Autowired private BulletinArchiveFolderRepository archiveFolderRepository;
    @Autowired private SurveyRepository surveyRepository;
    @Autowired private SurveyBulletinThreadService surveyBulletinThreadService;
    @Autowired private ScopeWidgetSummaryService widgetSummaryService;
    @Autowired private ContentVisibilityChecker visibilityChecker;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;

    private ScopeType scope;
    private Long scopeId;
    private String slug;
    private String base;
    private Long authorId;
    private Long memberId;
    private Long adminId;
    private Long systemAdminId;

    /** 下書きのまま削除したアンケートとその専用スレッド・返信。 */
    private Long deletedDraftSurveyId;
    private Long hiddenThreadId;
    private Long hiddenReplyId;
    /** 公開後に削除したアンケートとその専用スレッド。 */
    private Long deletedPublishedSurveyId;
    private Long keptThreadId;
    private Long plainThreadId;

    private void setUp(ScopeType target) throws Exception {
        scope = target;
        String key = UUID.randomUUID().toString().substring(0, 8);
        slug = "buldel-" + key;
        boolean team = scope == ScopeType.TEAM;
        var fixtureTransaction = new TransactionTemplate(transactionManager);
        fixtureTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        scopeId = fixtureTransaction.execute(status -> team
                ? TeamOrgFixtureHelper.insertTeam(em, "BULDEL チーム", slug)
                : TeamOrgFixtureHelper.insertOrganization(em, "BULDEL 組織", slug));
        base = (team ? "/api/v1/teams/" : "/api/v1/organizations/") + scopeId;
        authorId = insertUser("buldel-author-" + key + "@example.com");
        memberId = insertUser("buldel-member-" + key + "@example.com");
        adminId = insertUser("buldel-admin-" + key + "@example.com");
        systemAdminId = insertUser("buldel-sysadmin-" + key + "@example.com");
        for (Long u : List.of(authorId, memberId, adminId)) {
            MembershipTestHelper.insertMembership(em, u,
                    com.mannschaft.app.membership.domain.ScopeType.valueOf(scope.name()), scopeId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", team ? scopeId : null, team ? null : scopeId);
        MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);

        deletedDraftSurveyId = insertSurvey(SurveyStatus.DRAFT);
        hiddenThreadId = insertThread(HIDDEN_TITLE, "SURVEY", deletedDraftSurveyId);
        hiddenReplyId = replyRepository.save(BulletinReplyEntity.builder()
                .threadId(hiddenThreadId).authorId(authorId).body("BULDEL 返信").build()).getId();
        deletedPublishedSurveyId = insertSurvey(SurveyStatus.PUBLISHED);
        keptThreadId = insertThread(KEPT_TITLE, "SURVEY", deletedPublishedSurveyId);
        plainThreadId = insertThread("BULDEL 通常スレッド", null, null);
        deleteSurvey(deletedDraftSurveyId);
        deleteSurvey(deletedPublishedSurveyId);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = ScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-1/AC-3/AC-5/AC-7: 一覧は、下書きのまま削除したものを作成者・管理者を含む全員から除き、公開後に削除したものは残す。総数も一致する")
    void list(ScopeType target) throws Exception {
        setUp(target);
        for (Long u : List.of(memberId, authorId, adminId)) {
            JsonNode all = json(u, get(base + "/bulletin/threads").param("size", "100"));
            assertThat(ids(all)).containsExactlyInAnyOrder(plainThreadId, keptThreadId);
            assertThat(all.path("meta").path("total").asLong()).isEqualTo(2);
            JsonNode page = json(u, get(base + "/bulletin/threads").param("size", "1"));
            assertThat(ids(page)).hasSize(1);
            assertThat(page.path("meta").path("total").asLong()).as("1 件ずつでも総数は一覧と一致").isEqualTo(2);
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = ScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-1/AC-3/AC-7: 保管庫の一覧・フォルダ別件数・未分類件数にも、作成者・管理者を含む全員に出ない")
    void archive(ScopeType target) throws Exception {
        setUp(target);
        UUID folderId = archiveFolderRepository.save(BulletinArchiveFolderEntity.builder()
                .scopeType(scope).scopeId(scopeId).name("BULDEL フォルダ").createdBy(adminId).build()).getId();
        archive(hiddenThreadId, folderId);
        archive(keptThreadId, folderId);
        archive(plainThreadId, null);
        archive(insertDeletedDraftThread(), null);
        em.flush();
        em.clear();

        for (Long u : List.of(memberId, authorId, adminId)) {
            JsonNode tree = json(u, get(base + "/bulletin/archive/folders"));
            assertThat(tree.path("data").get(0).path("threadCount").asInt()).as("フォルダ別件数").isEqualTo(1);
            assertThat(tree.path("meta").path("unfiledThreadCount").asLong()).as("未分類件数").isEqualTo(1);
            assertArchived(u, "all", keptThreadId, plainThreadId);
            assertArchived(u, folderId.toString(), keptThreadId);
            assertArchived(u, "", plainThreadId);
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = ScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-1/AC-3: ダッシュボードの直近スレッド・未読数と一括既読の件数に、作成者・管理者を含む全員に出ない")
    void dashboardAndUnread(ScopeType target) throws Exception {
        setUp(target);
        for (Long u : List.of(memberId, authorId, adminId)) {
            // 組織ダッシュボードの掲示板欄は別スレッドで集計され、テストのトランザクション内の行が見えないため集計部品を直接呼ぶ
            String body = scope == ScopeType.TEAM ? raw(u, get("/api/v1/dashboard/team/" + slug))
                    : objectMapper.writeValueAsString(widgetSummaryService.buildOrgUnreadThreads(scopeId, u));
            assertThat(body).as("前提: 公開後に削除したものは出る").contains(KEPT_TITLE);
            assertThat(body).doesNotContain(HIDDEN_TITLE);
            assertThat(objectMapper.readTree(body).findValues("bulletin_count"))
                    .as("未読数").isNotEmpty().allSatisfy(n -> assertThat(n.asLong()).isEqualTo(2));
            if (scope == ScopeType.TEAM) {
                assertThat(json(u, get("/api/v1/dashboard/unread-threads"))
                        .path("data").path("total_unread_bulletin").asLong()).as("横断の未読数").isEqualTo(2);
            }
            JsonNode marked = json(u, post("/api/v1/bulletin/threads/read-all")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"scopeType\":\"" + scope + "\",\"scopeId\":" + scopeId + "}"));
            assertThat(marked.path("data").path("markedCount").asInt()).as("一括既読の件数").isEqualTo(2);
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = ScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-2/AC-3: 詳細・返信・既読・リアクション・添付・/surveys/{id}/thread は、作成者・管理者・SYSTEM_ADMIN を含む全員に不在と同一の応答")
    void singleEntriesAreAbsent(ScopeType target) throws Exception {
        setUp(target);
        for (Long u : List.of(memberId, authorId, adminId, systemAdminId)) {
            assertSameAsAbsent(u, id -> get(base + "/bulletin/threads/" + id), hiddenThreadId);
            assertSameAsAbsent(u, id -> get("/api/v1/bulletin/threads/{id}", id), hiddenThreadId);
            assertSameAsAbsent(u, id -> get(base + "/bulletin/threads/" + id + "/replies"), hiddenThreadId);
            assertSameAsAbsent(u, id -> post(base + "/bulletin/threads/" + id + "/replies")
                    .contentType(MediaType.APPLICATION_JSON).content("{\"body\":\"返信\"}"), hiddenThreadId);
            assertSameAsAbsent(u, id -> get("/api/v1/bulletin/threads/{id}/replies", id), hiddenThreadId);
            assertSameAsAbsent(u, id -> post("/api/v1/bulletin/threads/{id}/read", id), hiddenThreadId);
            assertSameAsAbsent(u, id -> get("/api/v1/bulletin/threads/{id}/attachments", id), hiddenThreadId);
            assertSameAsAbsent(u, id -> get("/api/v1/bulletin/replies/{id}/attachments", id), hiddenReplyId);
            assertSameAsAbsent(u, id -> get("/api/v1/bulletin/reactions")
                    .param("targetType", "THREAD").param("targetId", String.valueOf(id)), hiddenThreadId);
            assertSameAsAbsent(u, id -> delete("/api/v1/bulletin/threads/{id}", id), hiddenThreadId);
            assertSameAsAbsent(u, id -> get("/api/v1/surveys/{id}/thread", id), deletedDraftSurveyId);
            assertThat(visibilityChecker.canView(ReferenceType.BULLETIN_THREAD, hiddenThreadId, u))
                    .as("共通の可視性判定でも見えない").isFalse();
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = ScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-5: 公開後に削除したアンケートの専用スレッドは、メンバーに詳細・返信・/surveys/{id}/thread とも見えたまま")
    void publishedThenDeletedStaysVisible(ScopeType target) throws Exception {
        setUp(target);
        setAuth(memberId);
        mockMvc.perform(post(base + "/bulletin/threads/" + keptThreadId + "/replies")
                .contentType(MediaType.APPLICATION_JSON).content("{\"body\":\"BULDEL 残る返信\"}"))
                .andExpect(status().isCreated());
        assertThat(raw(memberId, get(base + "/bulletin/threads/" + keptThreadId))).contains(KEPT_TITLE);
        assertThat(raw(memberId, get("/api/v1/bulletin/threads/{id}", keptThreadId))).contains(KEPT_TITLE);
        assertThat(raw(memberId, get(base + "/bulletin/threads/" + keptThreadId + "/replies")))
                .contains("BULDEL 残る返信");
        assertThat(raw(memberId, get("/api/v1/surveys/{id}/thread", deletedPublishedSurveyId))).contains(KEPT_TITLE);
        assertThat(visibilityChecker.canView(ReferenceType.BULLETIN_THREAD, keptThreadId, memberId)).isTrue();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = ScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-1/AC-2: 下書きの削除より後に専用スレッドが作られても、全員から隠れる")
    void threadCreatedAfterDeletionIsHidden(ScopeType target) throws Exception {
        setUp(target);
        Long surveyId = insertSurvey(SurveyStatus.DRAFT);
        deleteSurvey(surveyId);
        Long lateThreadId = surveyBulletinThreadService
                .createForSurvey(surveyId, scope.name(), scopeId, "BULDEL 遅れて作成").getId();
        em.flush();
        em.clear();
        for (Long u : List.of(memberId, authorId, adminId)) {
            assertThat(ids(json(u, get(base + "/bulletin/threads").param("size", "100"))))
                    .containsExactlyInAnyOrder(plainThreadId, keptThreadId);
            assertSameAsAbsent(u, id -> get(base + "/bulletin/threads/" + id), lateThreadId);
        }
    }

    @AfterEach
    void removeCommittedScope() {
        if (scopeId == null) {
            return;
        }
        if (TestTransaction.isActive()) {
            TestTransaction.flagForRollback();
            TestTransaction.end();
        }
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, scope.name(), scopeId);
            String table = scope == ScopeType.TEAM ? "teams" : "organizations";
            em.createNativeQuery("DELETE FROM " + table + " WHERE id = :id AND slug = :slug")
                    .setParameter("id", scopeId).setParameter("slug", slug).executeUpdate();
        });
    }

    // ─── ヘルパー ───

    private void assertArchived(Long userId, String folder, Long... expected) throws Exception {
        JsonNode page = json(userId, get(base + "/bulletin/archive/threads")
                .param("folder_id", folder).param("size", "100"));
        assertThat(ids(page)).as("保管庫 folder=" + folder).containsExactlyInAnyOrder(expected);
        assertThat(page.path("meta").path("total").asLong()).isEqualTo(expected.length);
    }

    private Long insertDeletedDraftThread() throws Exception {
        Long surveyId = insertSurvey(SurveyStatus.DRAFT);
        Long threadId = insertThread(HIDDEN_TITLE, "SURVEY", surveyId);
        deleteSurvey(surveyId);
        return threadId;
    }

    /** 実際の削除 API で消す（状態は変わらず削除日時だけが入る）。 */
    private void deleteSurvey(Long surveyId) throws Exception {
        em.flush();
        em.clear();
        setAuth(authorId);
        mockMvc.perform(delete((scope == ScopeType.TEAM ? "/api/v1/teams/" : "/api/v1/organizations/")
                + slug + "/surveys/" + surveyId)).andExpect(status().isNoContent());
        em.flush();
        em.clear();
    }

    private void archive(Long threadId, UUID folderId) {
        BulletinThreadEntity thread = threadRepository.findById(threadId).orElseThrow();
        thread.archive();
        thread.assignArchiveFolder(folderId);
        threadRepository.save(thread);
    }

    /** 同じ URL 形で「存在しない ID」を叩いた応答と、指定 ID の応答が status・code・message まで一致する。 */
    private void assertSameAsAbsent(Long userId, Function<Long, MockHttpServletRequestBuilder> request, Long targetId)
            throws Exception {
        setAuth(userId);
        MvcResult absent = mockMvc.perform(request.apply(MISSING_ID)).andReturn();
        MvcResult actual = mockMvc.perform(request.apply(targetId)).andReturn();
        assertThat(absent.getResponse().getStatus())
                .as("前提: 不在 ID は 4xx であること（テスト自体の健全性）").isBetween(400, 499);
        assertThat(summary(actual)).as("応答は不在と一致すること: " + actual.getRequest().getRequestURI())
                .isEqualTo(summary(absent));
    }

    private String summary(MvcResult r) throws Exception {
        String body = r.getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode node = body.isBlank() ? objectMapper.createObjectNode() : objectMapper.readTree(body);
        return r.getResponse().getStatus() + "|" + node.path("error").path("code").asText()
                + "|" + node.path("error").path("message").asText();
    }

    private String raw(Long userId, MockHttpServletRequestBuilder request) throws Exception {
        setAuth(userId);
        return mockMvc.perform(request).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private JsonNode json(Long userId, MockHttpServletRequestBuilder request) throws Exception {
        return objectMapper.readTree(raw(userId, request));
    }

    private static List<Long> ids(JsonNode page) {
        List<Long> ids = new ArrayList<>();
        page.path("data").forEach(n -> ids.add(n.path("id").asLong()));
        return ids;
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private Long insertSurvey(SurveyStatus status) {
        return surveyRepository.save(SurveyEntity.builder()
                .scopeType(scope.name()).scopeId(scopeId).title("BULDEL アンケート").status(status)
                .createdBy(authorId).build()).getId();
    }

    private Long insertThread(String title, String sourceType, Long sourceId) {
        return threadRepository.save(BulletinThreadEntity.builder()
                .scopeType(scope).scopeId(scopeId)
                .authorId(sourceType == null ? authorId : null)
                .title(title).body("本文")
                .priority(Priority.INFO).readTrackingMode(ReadTrackingMode.INDIVIDUAL)
                .sourceType(sourceType).sourceId(sourceId)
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
                                + "VALUES (:email, :emailLookup, 'BULDEL', 'テスト', 'BULDEL テスト', 'ACTIVE', "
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
}
