package com.mannschaft.app.social.announcement;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.inbox.service.adapter.AnnouncementInboxAdapter;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.social.announcement.visibility.AnnouncementFeedVisibilityResolver;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.survey.SurveyStatus;
import com.mannschaft.app.survey.entity.SurveyEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * ALIC-1（CMP-261126-2258 の取りこぼし）: 下書きアンケートの専用掲示板スレッド（{@code source_type = 'SURVEY'}）を
 * BULLETIN_THREAD としてお知らせ化させない・既存のお知らせ行も一般向けに出さない（実 MySQL・Controller 経由）。
 *
 * <ul>
 *   <li><b>入口</b>（POST）: 親アンケートが公開済み（PUBLISHED / CLOSED）でない専用スレッドは、ADMIN・
 *       管理権限の無い DEPUTY_ADMIN が叩いても不在の sourceId と同一応答（404 {@code ANNOUNCE_006}）。
 *       既にお知らせ化済みでも重複の 409 {@code ANNOUNCE_003} を出さない（存在オラクルにしない）。TEAM・ORGANIZATION。</li>
 *   <li><b>出口</b>: 既にお知らせ化済みの行は、一般メンバーのスコープ一覧・{@code /announcements/me}・
 *       ダッシュボード・F00 Resolver・インボックスに出ない。</li>
 *   <li><b>回帰</b>: 親アンケートを公開すれば出る・お知らせ化できる。アンケートと無関係の通常スレッドは従来どおり。</li>
 * </ul>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("ALIC-1 下書きアンケートの専用スレッドは BULLETIN_THREAD としてもお知らせ化・表示しない（IT）")
class AnnouncementBulletinSurveyThreadSourcePublicationIT extends AbstractMySqlIntegrationTest {

    private static final long MISSING_ID = Long.MAX_VALUE;
    private static final String BULLETIN_THREAD = "BULLETIN_THREAD";

    @Autowired private AuthTokenService tokens;
    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private AnnouncementFeedRepository feedRepository;
    @Autowired private AnnouncementInboxAdapter inboxAdapter;
    @Autowired private AnnouncementFeedVisibilityResolver visibilityResolver;
    @PersistenceContext private EntityManager em;

    private String key;
    private Long teamId;
    private String teamSlug;
    private Long orgId;
    private String orgSlug;
    /** teamId・orgId の ADMIN（アンケートの作成者）。 */
    private Long adminId;
    /** teamId・orgId の DEPUTY_ADMIN（MANAGE_SURVEYS 等の権限なし）。 */
    private Long deputyId;
    /** teamId・orgId の一般メンバー。 */
    private Long memberId;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private final List<TeamOrgFixtureHelper.CommittedScope> committedParents = new ArrayList<>();

    private Long commitParent(com.mannschaft.app.membership.domain.ScopeType scope, String name, String slug) {
        var parent = TeamOrgFixtureHelper.commitScope(transactionManager, em, scope, name, slug);
        committedParents.add(parent);
        return parent.id();
    }

    @AfterEach
    void removeCommittedParents() {
        committedParents.forEach(parent -> parent.rollbackAndDelete(transactionManager, em));
    }

    @BeforeEach
    void setUp() {
        key = UUID.randomUUID().toString().substring(0, 8);
        teamSlug = "alic1-team-" + key;
        orgSlug = "alic1-org-" + key;
        teamId = commitParent(com.mannschaft.app.membership.domain.ScopeType.TEAM, "ALIC1 チーム " + key, teamSlug);
        orgId = commitParent(com.mannschaft.app.membership.domain.ScopeType.ORGANIZATION, "ALIC1 組織 " + key, orgSlug);
        adminId = insertUser("admin");
        deputyId = insertUser("deputy");
        memberId = insertUser("member");
        for (Long user : List.of(adminId, deputyId, memberId)) {
            MembershipTestHelper.insertMembership(em, user,
                    com.mannschaft.app.membership.domain.ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, user,
                    com.mannschaft.app.membership.domain.ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", null, orgId);
        MembershipTestHelper.insertUserRole(em, deputyId, "DEPUTY_ADMIN", teamId, null);
        MembershipTestHelper.insertUserRole(em, deputyId, "DEPUTY_ADMIN", null, orgId);
        em.flush();
    }

    @Test
    @DisplayName("入口: 親アンケートが下書きの専用スレッドは、ADMIN・権限なし DEPUTY_ADMIN とも不在の sourceId と同一（404 ANNOUNCE_006）・"
            + "行を作らない（TEAM・ORGANIZATION）")
    void create_draftSurveyThread_sameAsMissing() throws Exception {
        for (AnnouncementScopeType scope : List.of(AnnouncementScopeType.TEAM, AnnouncementScopeType.ORGANIZATION)) {
            Long threadId = surveyThread(scope, SurveyStatus.DRAFT, "入口");
            for (Long actor : List.of(adminId, deputyId)) {
                MvcResult missing = perform(actor, create(scope, MISSING_ID));
                assertThat(missing.getResponse().getStatus()).isEqualTo(404);
                assertThat(code(missing)).isEqualTo("ANNOUNCE_006");

                MvcResult actual = perform(actor, create(scope, threadId));
                String label = scope + " actor=" + actor;
                assertThat(actual.getResponse().getStatus()).as(label + ": status は不在と同一").isEqualTo(404);
                assertThat(json(actual)).as(label + ": 本文は不在と同一").isEqualTo(json(missing));
            }
            assertThat(feedCount(threadId)).as(scope + ": 行を作らない").isZero();
        }
    }

    @Test
    @DisplayName("入口: 既にお知らせ化済みの下書きスレッドでも 409 ANNOUNCE_003 を出さず、不在と同一（存在オラクルにしない）")
    void create_alreadyAnnouncedDraftThread_noDuplicateOracle() throws Exception {
        for (AnnouncementScopeType scope : List.of(AnnouncementScopeType.TEAM, AnnouncementScopeType.ORGANIZATION)) {
            Long threadId = surveyThread(scope, SurveyStatus.DRAFT, "重複");
            feed(scope, threadId, "ALIC1 重複 " + key);
            MvcResult missing = perform(adminId, create(scope, MISSING_ID));
            MvcResult actual = perform(adminId, create(scope, threadId));
            assertThat(actual.getResponse().getStatus()).as(scope + ": 409 ではなく不在と同一").isEqualTo(404);
            assertThat(json(actual)).isEqualTo(json(missing));
        }
    }

    @Test
    @DisplayName("回帰: 親アンケートが公開済み（PUBLISHED・CLOSED）の専用スレッドと通常スレッドは従来どおり ADMIN がお知らせ化できる（201）")
    void create_publishedSurveyThreadAndPlainThread_ok() throws Exception {
        for (AnnouncementScopeType scope : List.of(AnnouncementScopeType.TEAM, AnnouncementScopeType.ORGANIZATION)) {
            List<Long> threads = List.of(surveyThread(scope, SurveyStatus.PUBLISHED, "公開"),
                    surveyThread(scope, SurveyStatus.CLOSED, "締切"), plainThread(scope, "通常"));
            for (Long threadId : threads) {
                MvcResult result = perform(adminId, create(scope, threadId));
                assertThat(result.getResponse().getStatus()).as(scope + " thread=" + threadId).isEqualTo(201);
                assertThat(feedCount(threadId)).isEqualTo(1);
            }
        }
    }

    @Test
    @DisplayName("出口: お知らせ化済みの下書きスレッドは、一般メンバーのチーム一覧・/me・チームダッシュボードに題名ごと出ない。"
            + "親アンケートを公開すれば出る")
    void existingFeed_team_hiddenUntilPublished() throws Exception {
        String draftTitle = "ALIC1 下書きチーム題名 " + key;
        String plainTitle = "ALIC1 通常チーム題名 " + key;
        Long draftThread = surveyThread(AnnouncementScopeType.TEAM, SurveyStatus.DRAFT, "出口");
        Long draftFeed = feed(AnnouncementScopeType.TEAM, draftThread, draftTitle);
        Long plainFeed = feed(AnnouncementScopeType.TEAM, plainThread(AnnouncementScopeType.TEAM, "通常"), plainTitle);

        JsonNode list = body(memberId, get("/api/v1/teams/{t}/announcements", teamId).param("limit", "50"));
        assertThat(ids(list)).as("チーム一覧").contains(plainFeed).doesNotContain(draftFeed);
        assertThat(list.path("meta").path("unreadCount").asLong()).as("未読件数に数えない").isEqualTo(1);
        assertThat(ids(body(memberId, me()))).as("/me").contains(plainFeed).doesNotContain(draftFeed);
        String dashboard = raw(memberId, get("/api/v1/dashboard/team/" + teamSlug));
        assertThat(dashboard).as("ダッシュボード（前提: 通常スレッドは出る）").contains(plainTitle);
        assertThat(dashboard).as("ダッシュボードに下書きの題名を出さない").doesNotContain(draftTitle);

        publishSurveyOf(draftThread);
        assertThat(ids(body(memberId, get("/api/v1/teams/{t}/announcements", teamId).param("limit", "50"))))
                .as("公開後はチーム一覧に出る").contains(plainFeed, draftFeed);
        assertThat(ids(body(memberId, me()))).as("公開後は /me に出る").contains(draftFeed);
        assertThat(raw(memberId, get("/api/v1/dashboard/team/" + teamSlug))).as("公開後はダッシュボードに出る")
                .contains(draftTitle);
    }

    @Test
    @DisplayName("出口: 組織でも同じ（組織一覧・/me・組織ダッシュボードに出ず、公開後は出る）")
    void existingFeed_org_hiddenUntilPublished() throws Exception {
        String draftTitle = "ALIC1 下書き組織題名 " + key;
        String plainTitle = "ALIC1 通常組織題名 " + key;
        Long draftThread = surveyThread(AnnouncementScopeType.ORGANIZATION, SurveyStatus.DRAFT, "出口");
        Long draftFeed = feed(AnnouncementScopeType.ORGANIZATION, draftThread, draftTitle);
        Long plainFeed = feed(AnnouncementScopeType.ORGANIZATION,
                plainThread(AnnouncementScopeType.ORGANIZATION, "通常"), plainTitle);

        assertThat(ids(body(memberId, get("/api/v1/organizations/{o}/announcements", orgId).param("limit", "50"))))
                .as("組織一覧").contains(plainFeed).doesNotContain(draftFeed);
        assertThat(ids(body(memberId, me()))).as("/me").contains(plainFeed).doesNotContain(draftFeed);
        String dashboard = raw(memberId, get("/api/v1/dashboard/organization/" + orgSlug));
        assertThat(dashboard).as("組織ダッシュボード（前提: 通常スレッドは出る）").contains(plainTitle);
        assertThat(dashboard).as("組織ダッシュボードに下書きの題名を出さない").doesNotContain(draftTitle);

        publishSurveyOf(draftThread);
        assertThat(ids(body(memberId, get("/api/v1/organizations/{o}/announcements", orgId).param("limit", "50"))))
                .as("公開後は組織一覧に出る").contains(plainFeed, draftFeed);
        assertThat(raw(memberId, get("/api/v1/dashboard/organization/" + orgSlug))).as("公開後は組織ダッシュボードに出る")
                .contains(draftTitle);
    }

    @Test
    @DisplayName("出口: F00 Resolver・インボックス（一括判定 retainPublished・単件判定）でも下書きスレッドのお知らせは不可視、公開後は可視")
    void existingFeed_resolverAndInbox() throws Exception {
        Long draftThread = surveyThread(AnnouncementScopeType.TEAM, SurveyStatus.DRAFT, "Resolver");
        Long draftFeed = feed(AnnouncementScopeType.TEAM, draftThread, "ALIC1 Resolver " + key);
        Long plainFeed = feed(AnnouncementScopeType.TEAM, plainThread(AnnouncementScopeType.TEAM, "通常"),
                "ALIC1 通常 Resolver " + key);
        em.flush();

        assertThat(visibilityResolver.filterAccessible(List.of(plainFeed, draftFeed), memberId))
                .containsExactly(plainFeed);
        assertThat(visibilityResolver.canView(draftFeed, memberId)).isFalse();
        assertThat(inboxAdapter.isVisibleTo(memberId, draftFeed)).isFalse();
        assertThat(inboxAdapter.isVisibleTo(memberId, plainFeed)).isTrue();

        publishSurveyOf(draftThread);
        em.clear();
        assertThat(visibilityResolver.canView(draftFeed, memberId)).isTrue();
        assertThat(inboxAdapter.isVisibleTo(memberId, draftFeed)).isTrue();
    }

    @Test
    @DisplayName("下書きのまま削除したアンケートの専用スレッドは、お知らせ化の入口が不在と同一で、既存のお知らせも題名ごと出ない"
            + "（TEAM・ORGANIZATION。ADMIN＝作成者を含む）")
    void deletedDraftSurveyThread_neverAnnounced() throws Exception {
        for (AnnouncementScopeType scope : List.of(AnnouncementScopeType.TEAM, AnnouncementScopeType.ORGANIZATION)) {
            String hiddenTitle = "ALIC1 削除済み下書き題名 " + scope + " " + key;
            String plainTitle = "ALIC1 通常題名 " + scope + " " + key;
            Long threadId = surveyThread(scope, SurveyStatus.DRAFT, "削除");
            Long hiddenFeed = feed(scope, threadId, hiddenTitle);
            Long plainFeed = feed(scope, plainThread(scope, "通常"), plainTitle);
            em.flush();
            em.createNativeQuery("UPDATE surveys SET deleted_at = NOW() WHERE id = "
                            + "(SELECT source_id FROM bulletin_threads WHERE id = :id)")
                    .setParameter("id", threadId).executeUpdate();
            em.clear();

            assertThat(json(perform(adminId, create(scope, threadId))))
                    .as(scope + ": 入口は不在と同一").isEqualTo(json(perform(adminId, create(scope, MISSING_ID))));
            boolean team = scope == AnnouncementScopeType.TEAM;
            for (Long viewer : List.of(memberId, adminId)) {
                assertThat(ids(body(viewer, get(team ? "/api/v1/teams/{s}/announcements"
                        : "/api/v1/organizations/{s}/announcements", scopeId(scope)).param("limit", "50"))))
                        .as(scope + " 一覧").contains(plainFeed).doesNotContain(hiddenFeed);
                assertThat(raw(viewer, me())).as(scope + " /me").contains(plainTitle).doesNotContain(hiddenTitle);
                assertThat(raw(viewer, get(team ? "/api/v1/dashboard/team/" + teamSlug
                        : "/api/v1/dashboard/organization/" + orgSlug)))
                        .as(scope + " ダッシュボード").contains(plainTitle).doesNotContain(hiddenTitle)
                        .doesNotContain("ALIC1 アンケート 削除 " + key);
                assertThat(visibilityResolver.canView(hiddenFeed, viewer)).isFalse();
                assertThat(inboxAdapter.isVisibleTo(viewer, hiddenFeed)).isFalse();
            }
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // フィクスチャ
    // ═════════════════════════════════════════════════════════════════════

    /** アンケートと、その専用スレッド（アンケート作成時の自動生成と同じ形: source_type=SURVEY・author なし）を作る。 */
    private Long surveyThread(AnnouncementScopeType scope, SurveyStatus status, String label) {
        Long scopeId = scopeId(scope);
        SurveyEntity survey = SurveyEntity.builder().scopeType(scope.name()).scopeId(scopeId)
                .title("ALIC1 アンケート " + label + " " + key).description("説明").status(status)
                .createdBy(adminId)
                .publishedAt(status == SurveyStatus.DRAFT ? null : LocalDateTime.now().minusDays(1)).build();
        em.persist(survey);
        em.flush();
        BulletinThreadEntity thread = BulletinThreadEntity.builder()
                .scopeType(ScopeType.valueOf(scope.name())).scopeId(scopeId).authorId(null)
                .title(survey.getTitle() + " — 掲示板").body("").sourceType("SURVEY").sourceId(survey.getId()).build();
        em.persist(thread);
        em.flush();
        return thread.getId();
    }

    private Long plainThread(AnnouncementScopeType scope, String label) {
        BulletinThreadEntity thread = BulletinThreadEntity.builder()
                .scopeType(ScopeType.valueOf(scope.name())).scopeId(scopeId(scope)).authorId(adminId)
                .title("ALIC1 通常スレッド " + label + " " + key).body("本文").build();
        em.persist(thread);
        em.flush();
        return thread.getId();
    }

    private void publishSurveyOf(Long threadId) {
        em.flush();
        em.createNativeQuery("UPDATE surveys SET status = 'PUBLISHED', published_at = NOW() WHERE id = "
                        + "(SELECT source_id FROM bulletin_threads WHERE id = :id)")
                .setParameter("id", threadId).executeUpdate();
        em.clear();
    }

    private Long feed(AnnouncementScopeType scope, Long threadId, String title) {
        return feedRepository.saveAndFlush(AnnouncementFeedEntity.builder()
                .scopeType(scope).scopeId(scopeId(scope)).sourceType(AnnouncementSourceType.BULLETIN_THREAD)
                .sourceId(threadId).authorId(adminId).titleCache(title).excerptCache("ALIC1 抜粋")
                .visibility(AnnouncementVisibility.MEMBERS_AND_ABOVE).build()).getId();
    }

    private Long scopeId(AnnouncementScopeType scope) {
        return scope == AnnouncementScopeType.TEAM ? teamId : orgId;
    }

    private MockHttpServletRequestBuilder create(AnnouncementScopeType scope, Long sourceId) {
        String path = scope == AnnouncementScopeType.TEAM
                ? "/api/v1/teams/{s}/announcements" : "/api/v1/organizations/{s}/announcements";
        return post(path, scopeId(scope)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"sourceType\":\"%s\",\"sourceId\":%d}".formatted(BULLETIN_THREAD, sourceId));
    }

    private static MockHttpServletRequestBuilder me() {
        return get("/api/v1/announcements/me").param("limit", "50").param("include_read", "true");
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private MvcResult perform(Long actorId, MockHttpServletRequestBuilder request) throws Exception {
        em.flush();
        em.clear();
        SecurityContextHolder.clearContext();
        request.header("Authorization", "Bearer " + tokens.issueAccessToken(actorId, List.of("MEMBER")));
        request.header("Accept-Language", "ja");
        MvcResult result = mockMvc.perform(request).andReturn();
        em.flush();
        return result;
    }

    private String raw(Long actorId, MockHttpServletRequestBuilder request) throws Exception {
        MvcResult result = perform(actorId, request);
        assertThat(result.getResponse().getStatus()).as("200").isEqualTo(200);
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private JsonNode body(Long actorId, MockHttpServletRequestBuilder request) throws Exception {
        return objectMapper.readTree(raw(actorId, request));
    }

    private static List<Long> ids(JsonNode page) {
        List<Long> ids = new ArrayList<>();
        page.path("data").forEach(n -> ids.add(n.path("id").asLong()));
        return ids;
    }

    private JsonNode json(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private String code(MvcResult result) throws Exception {
        return json(result).path("error").path("code").asText();
    }

    private long feedCount(Long threadId) {
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM announcement_feeds "
                        + "WHERE source_type = 'BULLETIN_THREAD' AND source_id = :s")
                .setParameter("s", threadId).getSingleResult()).longValue();
    }

    private Long insertUser(String label) {
        String email = "alic1-" + label + "-" + key + "@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery("INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                        + "is_searchable, handle_searchable, contact_approval_required, online_visibility, "
                        + "dm_receive_from, encryption_key_version, locale, timezone, reporting_restricted, "
                        + "follow_list_visibility, care_notification_enabled, offline_only, created_at, updated_at) "
                        + "VALUES (:e, :emailLookup, 'ALIC1', 'テスト', 'ALIC1 テスト', 'ACTIVE', 1, 1, 1, 'NOBODY', 'ANYONE', 1, "
                        + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("e", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }
}
