package com.mannschaft.app.social.announcement;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.circulation.CirculationStatus;
import com.mannschaft.app.circulation.entity.CirculationDocumentEntity;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.committee.entity.CommitteeDistributionLogEntity;
import com.mannschaft.app.committee.entity.CommitteeEntity;
import com.mannschaft.app.committee.entity.CommitteeStatus;
import com.mannschaft.app.committee.entity.ConfirmationMode;
import com.mannschaft.app.committee.entity.DistributionScope;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.survey.SurveyStatus;
import com.mannschaft.app.survey.entity.SurveyEntity;
import com.mannschaft.app.timeline.PostScopeType;
import com.mannschaft.app.timeline.entity.TimelinePostEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261202-1137（案B）試練: お知らせ作成（POST /api/v1/teams/{id}/announcements・組織版）の sourceId 検証が
 * 存在オラクルにならないこと（実 MySQL・実 Security・JWT。{@code @MockitoBean} なし。Guard / Gate も本物）。
 *
 * <p>作成資格（元の著者本人、またはスコープ ADMIN 以上）がある者だけが重複の 409 {@code ANNOUNCE_003} を受け取り、
 * それ以外の拒否（不在・他スコープ・他テナント・個人ブログ・ソーシャルプロフィール・下書き・作成資格なし）は、
 * <b>同じ操作者・同じ path で sourceId={@code Long.MAX_VALUE}（確実に不在）を送った応答</b>と
 * status・{@code error.code}・{@code error.message} が一致し、お知らせ行を作らない（AC-1〜AC-4・AC-6・AC-7・AC-8）。
 * 比較は不在の応答との相対で行うので、入口にスコープの門（CMP-261207-0819）が入って不在が別コードになっても成り立つ。
 * 旧 {@code ANNOUNCE_005}（400）・{@code ANNOUNCE_007}（400）・作成での {@code ANNOUNCE_002}（403）は応答に出ない（AC-9）。</p>
 *
 * <p>操作者は 6 区分: スコープ ADMIN／著者 MEMBER／非著者 MEMBER／SUPPORTER／他テナント ADMIN（自分の所属スコープの path）／
 * 他テナント所属で被害スコープに非所属の者（被害スコープの path に直接送る）。「他テナント公開」の元は、どの操作者も所属しない
 * 第三のチーム・組織に置く（著者は著者 MEMBER 本人。著者本人が送っても不在と同一であることを見る）。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261202-1137 お知らせ作成: 元投稿 ID の拒否は作成資格者の重複 409 を除き不在と同一（IT）")
class AnnouncementCreateSourceConcealmentIT extends AbstractMySqlIntegrationTest {

    /** 確実に存在しない sourceId（比較の基準）。 */
    private static final long MISSING_ID = Long.MAX_VALUE;

    /** 応答に出てはならない旧コード（AC-9。作成での ANNOUNCE_002 を含む）。 */
    private static final Set<String> RETIRED_CODES = Set.of("ANNOUNCE_005", "ANNOUNCE_007", "ANNOUNCE_002");

    private static final List<AnnouncementScopeType> SCOPES =
            List.of(AnnouncementScopeType.TEAM, AnnouncementScopeType.ORGANIZATION);

    @Autowired private AuthTokenService tokens;
    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private AnnouncementFeedRepository feedRepository;
    @PersistenceContext private EntityManager em;

    private String key;
    /** 被害スコープ（元コンテンツの所属先）。 */
    private Long teamId;
    private Long orgId;
    /** 他テナント（他テナント ADMIN・部外者の所属先）。 */
    private Long otherTeamId;
    private Long otherOrgId;
    /** 第三のスコープ（「他テナント公開」の元の置き場。誰も所属しない）。 */
    private Long foreignTeamId;
    private Long foreignOrgId;

    private Long adminId;
    private Long authorId;
    private Long nonAuthorId;
    private Long supporterId;
    private Long otherAdminId;
    private Long outsiderId;

    /** 操作者 6 区分。 */
    enum Actor {
        /** 被害スコープの ADMIN。 */
        ADMIN,
        /** 被害スコープの MEMBER で、元の著者。 */
        AUTHOR,
        /** 被害スコープの MEMBER で、著者ではない。 */
        NON_AUTHOR,
        /** 被害スコープの SUPPORTER。 */
        SUPPORTER,
        /** 他テナントの ADMIN が、自分の所属スコープの path から送る。 */
        OTHER_TENANT_ADMIN_OWN_PATH,
        /** 他テナント所属・被害スコープ非所属の者が、被害スコープの path に直接送る。 */
        OUTSIDER_VICTIM_PATH;

        /** 作成資格（著者本人 or スコープ ADMIN 以上）があるか。 */
        boolean privileged() {
            return this == ADMIN || this == AUTHOR;
        }
    }

    /** BLOG_POST の記事状態。 */
    enum BlogState {
        FOREIGN_PUBLISHED, PERSONAL_PUBLISHED, SOCIAL_PROFILE, SAME_SCOPE_DRAFT, SAME_SCOPE_PUBLISHED,
        SAME_SCOPE_ANNOUNCED
    }

    @BeforeEach
    void setUp() {
        key = UUID.randomUUID().toString().substring(0, 8);
        teamId = insertTeam("v");
        orgId = insertOrganization("v");
        otherTeamId = insertTeam("o");
        otherOrgId = insertOrganization("o");
        foreignTeamId = insertTeam("f");
        foreignOrgId = insertOrganization("f");

        adminId = insertUser("admin");
        authorId = insertUser("author");
        nonAuthorId = insertUser("nonauthor");
        supporterId = insertUser("supporter");
        otherAdminId = insertUser("otheradmin");
        outsiderId = insertUser("outsider");

        MembershipTestHelper.insertMembership(em, adminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, adminId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", null, orgId);
        for (Long member : List.of(authorId, nonAuthorId)) {
            MembershipTestHelper.insertMembership(em, member, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, member, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertMembership(em, supporterId, ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, supporterId, ScopeType.ORGANIZATION, orgId, RoleKind.SUPPORTER);

        MembershipTestHelper.insertMembership(em, otherAdminId, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, otherAdminId, "ADMIN", otherTeamId, null);
        MembershipTestHelper.insertMembership(em, otherAdminId, ScopeType.ORGANIZATION, otherOrgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, otherAdminId, "ADMIN", null, otherOrgId);
        MembershipTestHelper.insertMembership(em, outsiderId, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, outsiderId, ScopeType.ORGANIZATION, otherOrgId, RoleKind.MEMBER);
        em.flush();
    }

    // ═════════════════════════════════════════════════════════════════════
    // BLOG_POST: 記事状態 × 操作者 × TEAM/ORG の全セル
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("BLOG_POST 全セル")
    class BlogPost {

        @ParameterizedTest(name = "AC-1/3/4/5/6/7: BLOG_POST {0} × 6 区分 × TEAM/ORGANIZATION")
        @EnumSource(BlogState.class)
        @DisplayName("BLOG_POST: 作成資格者の 201・409 を除き、全セルで不在の sourceId と同一・行を作らない")
        void blogPost_allCells(BlogState state) throws Exception {
            for (AnnouncementScopeType scope : SCOPES) {
                for (Actor actor : Actor.values()) {
                    String label = "BLOG_POST " + state + " " + scope + " " + actor;
                    Long sourceId = blogSource(state, scope);
                    long feedsBefore = feedCount("BLOG_POST", sourceId);
                    MvcResult actual = perform(actor, create(scope, pathScopeId(actor, scope), "BLOG_POST", sourceId));

                    boolean createAllowed = state == BlogState.SAME_SCOPE_PUBLISHED && actor.privileged();
                    boolean conflictAllowed = state == BlogState.SAME_SCOPE_ANNOUNCED && actor.privileged();
                    if (createAllowed) {
                        assertCreated(label, actual, scope, "BLOG_POST", sourceId, actorId(actor), "N1137 記事 " + key);
                    } else if (conflictAllowed) {
                        assertThat(actual.getResponse().getStatus()).as(label + ": 作成資格者の重複は 409").isEqualTo(409);
                        assertThat(code(actual)).as(label).isEqualTo("ANNOUNCE_003");
                        assertThat(feedCount("BLOG_POST", sourceId)).as(label + ": 既存の 1 行のまま").isEqualTo(feedsBefore);
                    } else {
                        assertSameAsMissing(label, actor, scope, "BLOG_POST", actual);
                        assertThat(feedCount("BLOG_POST", sourceId)).as(label + ": 拒否では行を作らない")
                                .isEqualTo(feedsBefore);
                    }
                }
            }
        }

        /** セルごとに新しい元を作る（201 のセルで行が増えても他のセルへ影響させない）。 */
        private Long blogSource(BlogState state, AnnouncementScopeType scope) {
            Long own = ownScopeId(scope);
            return switch (state) {
                case FOREIGN_PUBLISHED -> blog(scope, foreignScopeId(scope), null, null, PostStatus.PUBLISHED);
                case PERSONAL_PUBLISHED -> blog(null, null, authorId, null, PostStatus.PUBLISHED);
                // chk_bp_scope / chk_bp_social_profile（V6.002）: social_profile_id を持つ記事は user_id（著者）必須
                case SOCIAL_PROFILE -> blog(null, null, authorId, socialProfile(authorId), PostStatus.PUBLISHED);
                case SAME_SCOPE_DRAFT -> blog(scope, own, null, null, PostStatus.DRAFT);
                case SAME_SCOPE_PUBLISHED -> blog(scope, own, null, null, PostStatus.PUBLISHED);
                case SAME_SCOPE_ANNOUNCED -> {
                    Long id = blog(scope, own, null, null, PostStatus.PUBLISHED);
                    feed(scope, own, AnnouncementSourceType.BLOG_POST, id);
                    yield id;
                }
            };
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // BULLETIN_THREAD・TIMELINE_POST・SURVEY・CIRCULATION_DOCUMENT
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("BLOG_POST 以外の公開済みの元")
    class OtherSourceTypes {

        @ParameterizedTest(name = "AC-2/6/7: {0} 他スコープ公開 × 6 区分 × TEAM/ORGANIZATION → 不在と同一")
        @EnumSource(value = AnnouncementSourceType.class,
                names = {"BULLETIN_THREAD", "TIMELINE_POST", "SURVEY", "CIRCULATION_DOCUMENT"})
        @DisplayName("AC-2: 公開済みの他スコープの元は、著者本人・ADMIN を含む全区分で不在と同一（旧 400 ANNOUNCE_005）")
        void foreignPublished_sameAsMissing(AnnouncementSourceType type) throws Exception {
            for (AnnouncementScopeType scope : SCOPES) {
                Long sourceId = source(type, scope, foreignScopeId(scope));
                for (Actor actor : Actor.values()) {
                    String label = type + " 他スコープ公開 " + scope + " " + actor;
                    MvcResult actual = perform(actor, create(scope, pathScopeId(actor, scope), type.name(), sourceId));
                    assertSameAsMissing(label, actor, scope, type.name(), actual);
                }
                assertThat(feedCount(type.name(), sourceId)).as(type + " " + scope + ": 行を作らない").isZero();
            }
        }

        @ParameterizedTest(name = "AC-3/5/6/7: {0} 同スコープ公開 × 6 区分 × TEAM/ORGANIZATION")
        @EnumSource(value = AnnouncementSourceType.class,
                names = {"BULLETIN_THREAD", "TIMELINE_POST", "SURVEY", "CIRCULATION_DOCUMENT"})
        @DisplayName("AC-3/AC-5: 同スコープの公開済みの元は ADMIN・著者だけ 201、非著者・SUPPORTER・他テナント・非所属は不在と同一"
                + "（旧 403 ANNOUNCE_002 / 400 ANNOUNCE_005）")
        void sameScopePublished(AnnouncementSourceType type) throws Exception {
            for (AnnouncementScopeType scope : SCOPES) {
                for (Actor actor : Actor.values()) {
                    String label = type + " 同スコープ公開 " + scope + " " + actor;
                    Long sourceId = source(type, scope, ownScopeId(scope));
                    MvcResult actual = perform(actor, create(scope, pathScopeId(actor, scope), type.name(), sourceId));
                    if (actor.privileged()) {
                        assertCreated(label, actual, scope, type.name(), sourceId, actorId(actor), null);
                    } else {
                        assertSameAsMissing(label, actor, scope, type.name(), actual);
                        assertThat(feedCount(type.name(), sourceId)).as(label + ": 拒否では行を作らない").isZero();
                    }
                }
            }
        }

        @ParameterizedTest(name = "AC-4/6/7: {0} お知らせ化済み × 6 区分 × TEAM/ORGANIZATION")
        @EnumSource(value = AnnouncementSourceType.class,
                names = {"BULLETIN_THREAD", "TIMELINE_POST", "SURVEY", "CIRCULATION_DOCUMENT"})
        @DisplayName("AC-4: お知らせ化済みの元で 409 ANNOUNCE_003 を受けるのは著者と ADMIN だけ。他は不在と同一・行は増えない")
        void alreadyAnnounced(AnnouncementSourceType type) throws Exception {
            for (AnnouncementScopeType scope : SCOPES) {
                Long sourceId = source(type, scope, ownScopeId(scope));
                feed(scope, ownScopeId(scope), type, sourceId);
                for (Actor actor : Actor.values()) {
                    String label = type + " お知らせ化済み " + scope + " " + actor;
                    MvcResult actual = perform(actor, create(scope, pathScopeId(actor, scope), type.name(), sourceId));
                    if (actor.privileged()) {
                        assertThat(actual.getResponse().getStatus()).as(label + ": 作成資格者の重複は 409").isEqualTo(409);
                        assertThat(code(actual)).as(label).isEqualTo("ANNOUNCE_003");
                    } else {
                        assertSameAsMissing(label, actor, scope, type.name(), actual);
                    }
                }
                assertThat(feedCount(type.name(), sourceId)).as(type + " " + scope + ": 既存の 1 行のまま").isEqualTo(1);
            }
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // TEAM / ORG path で受け付けない sourceType（AC-6）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("TEAM / ORGANIZATION path で受け付けない sourceType")
    class UnsupportedSourceTypes {

        @ParameterizedTest(name = "AC-6/7: {0} を TEAM/ORGANIZATION path で送る → 不在と同一")
        @EnumSource(value = AnnouncementSourceType.class,
                names = {"COMMITTEE_DECISION", "COMMITTEE_MINUTES", "TODO", "SCHEDULE", "ADVERTISER_CAMPAIGN"})
        @DisplayName("AC-6: COMMITTEE_*（実在する委員会配信ログ）・TODO・SCHEDULE・ADVERTISER_CAMPAIGN は、"
                + "ADMIN・著者でも不在の sourceId と同一（旧 400 ANNOUNCE_005）・行を作らない")
        void unsupported_sameAsMissing(AnnouncementSourceType type) throws Exception {
            for (AnnouncementScopeType scope : SCOPES) {
                // COMMITTEE_* は実在する委員会の配信ログ（fk_cdl_committee）。それ以外は実在 ID 不要のため同じ ID を流用する
                Long sourceId = committeeLog(committee());
                for (Actor actor : List.of(Actor.ADMIN, Actor.AUTHOR, Actor.NON_AUTHOR)) {
                    String label = type + " " + scope + " " + actor;
                    MvcResult actual = perform(actor, create(scope, pathScopeId(actor, scope), type.name(), sourceId));
                    assertSameAsMissing(label, actor, scope, type.name(), actual);
                }
                assertThat(feedCount(type.name(), sourceId)).as(type + " " + scope + ": 行を作らない").isZero();
            }
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 判定ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    /**
     * AC-7: 同じ操作者・同じ path で sourceId={@link #MISSING_ID} を送った応答と、status・error.code・error.message が一致する。
     * AC-8/AC-9: 拒否理由（旧 005/007/002）を応答に出さない。
     */
    private void assertSameAsMissing(String label, Actor actor, AnnouncementScopeType scope, String sourceType,
                                     MvcResult actual) throws Exception {
        MvcResult missing = perform(actor, create(scope, pathScopeId(actor, scope), sourceType, MISSING_ID));
        int missingStatus = missing.getResponse().getStatus();
        // 基準は 404 かつ error.code あり。コード値は入口の門（CMP-261207-0819）で COMMON_005 等へ変わりうるので固定しない
        assertThat(missingStatus).as(label + ": 基準（不在の sourceId）は 404 であること").isEqualTo(404);
        assertThat(code(missing)).as(label + ": 基準（不在の sourceId）は error.code を持つこと").isNotBlank();

        assertThat(code(actual)).as(label + ": 旧コード（ANNOUNCE_005/007/002）を出さない").isNotIn(RETIRED_CODES);
        assertThat(actual.getResponse().getStatus()).as(label + ": status は不在と同一")
                .isEqualTo(missingStatus);
        assertThat(code(actual)).as(label + ": error.code は不在と同一").isEqualTo(code(missing));
        assertThat(message(actual)).as(label + ": error.message は不在と同一（拒否理由を出さない）")
                .isEqualTo(message(missing));
    }

    /** AC-5: 正当経路は 201 で、写しの属性が従来どおり。 */
    private void assertCreated(String label, MvcResult actual, AnnouncementScopeType scope, String sourceType,
                               Long sourceId, Long requesterId, String expectedTitle) throws Exception {
        assertThat(actual.getResponse().getStatus()).as(label + ": 作成資格者は 201").isEqualTo(201);
        JsonNode data = json(actual).path("data");
        assertThat(data.path("sourceType").asText()).as(label).isEqualTo(sourceType);
        assertThat(data.path("sourceId").asLong()).as(label).isEqualTo(sourceId);
        Object[] row = (Object[]) em.createNativeQuery("SELECT scope_type, scope_id, author_id, priority, visibility, "
                        + "title_cache FROM announcement_feeds WHERE source_type = :t AND source_id = :s")
                .setParameter("t", sourceType).setParameter("s", sourceId).getSingleResult();
        assertThat(String.valueOf(row[0])).as(label + ": scope_type").isEqualTo(scope.name());
        assertThat(((Number) row[1]).longValue()).as(label + ": scope_id").isEqualTo(ownScopeId(scope));
        assertThat(((Number) row[2]).longValue()).as(label + ": author_id は依頼者").isEqualTo(requesterId);
        assertThat(String.valueOf(row[3])).as(label + ": priority（元の優先度の写し）").isEqualTo("NORMAL");
        assertThat(String.valueOf(row[4])).as(label + ": visibility（元の公開範囲の写し）").isEqualTo("MEMBERS_AND_ABOVE");
        if (expectedTitle != null) {
            assertThat(String.valueOf(row[5])).as(label + ": title_cache（元タイトルの写し）").isEqualTo(expectedTitle);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // フィクスチャ
    // ═════════════════════════════════════════════════════════════════════

    private Long blog(AnnouncementScopeType scope, Long scopeId, Long personalUserId, Long socialProfileId,
                      PostStatus status) {
        BlogPostEntity.BlogPostEntityBuilder<?, ?> builder = BlogPostEntity.builder().authorId(authorId)
                .title("N1137 記事 " + key).slug("n1137-" + UUID.randomUUID()).body("本文")
                .visibility(Visibility.MEMBERS_ONLY).postType(PostType.BLOG).status(status)
                .publishedAt(status == PostStatus.PUBLISHED ? LocalDateTime.now().minusDays(1) : null)
                .userId(personalUserId).socialProfileId(socialProfileId);
        if (scope == AnnouncementScopeType.TEAM) {
            builder.teamId(scopeId);
        } else if (scope == AnnouncementScopeType.ORGANIZATION) {
            builder.organizationId(scopeId);
        }
        BlogPostEntity post = builder.build();
        em.persist(post);
        em.flush();
        return post.getId();
    }

    /** BLOG_POST 以外の公開済みの元（著者は著者 MEMBER）。 */
    private Long source(AnnouncementSourceType type, AnnouncementScopeType scope, Long scopeId) {
        return switch (type) {
            case BULLETIN_THREAD -> {
                BulletinThreadEntity thread = BulletinThreadEntity.builder()
                        .scopeType(com.mannschaft.app.bulletin.ScopeType.valueOf(scope.name())).scopeId(scopeId)
                        .authorId(authorId).title("N1137 スレッド " + key).body("本文").build();
                em.persist(thread);
                em.flush();
                yield thread.getId();
            }
            case TIMELINE_POST -> {
                TimelinePostEntity post = TimelinePostEntity.builder().scopeType(PostScopeType.valueOf(scope.name()))
                        .scopeId(scopeId).userId(authorId).content("N1137 投稿 " + key)
                        .status(com.mannschaft.app.timeline.PostStatus.PUBLISHED).build();
                em.persist(post);
                em.flush();
                yield post.getId();
            }
            case SURVEY -> {
                SurveyEntity survey = SurveyEntity.builder().scopeType(scope.name()).scopeId(scopeId)
                        .title("N1137 アンケート " + key).description("説明").status(SurveyStatus.PUBLISHED)
                        .createdBy(authorId).publishedAt(LocalDateTime.now().minusDays(1)).build();
                em.persist(survey);
                em.flush();
                yield survey.getId();
            }
            case CIRCULATION_DOCUMENT -> {
                CirculationDocumentEntity doc = CirculationDocumentEntity.builder().scopeType(scope.name())
                        .scopeId(scopeId).createdBy(authorId).title("N1137 回覧 " + key).body("本文")
                        .status(CirculationStatus.ACTIVE).build();
                em.persist(doc);
                em.flush();
                yield doc.getId();
            }
            default -> throw new IllegalArgumentException("対象外の sourceType: " + type);
        };
    }

    /**
     * 実在する委員会配信ログ（TEAM / ORG path からの参照を拒否できることを見る）。
     * committee_id は fk_cdl_committee（V13.039）により実在する委員会を指す。content_type は V13.039 の列挙値。
     */
    private Long committeeLog(Long committeeId) {
        CommitteeDistributionLogEntity log = CommitteeDistributionLogEntity.builder().committeeId(committeeId)
                .contentType("CUSTOM_MESSAGE").customTitle("N1137 委員会決定 " + key).targetScope(DistributionScope.COMMITTEE_ONLY)
                .announcementEnabled(true).confirmationMode(ConfirmationMode.NONE).createdBy(authorId).build();
        em.persist(log);
        em.flush();
        return log.getId();
    }

    /**
     * 被害組織に属する委員会を1件作る。IT のスキーマは Flyway ではなく Entity からの生成（application-test.yml の
     * ddl-auto: create）なので、native INSERT では Entity の {@code @Builder.Default} が効かず、既定値を持たない
     * NOT NULL 列（default_announcement_enabled・disclose_* 等）が埋まらない。Entity 経由で永続化して全列を埋める。
     * uq_committees_org_name は名前の一意化で避け、実在する組織を親にする。
     */
    private Long committee() {
        CommitteeEntity committee = CommitteeEntity.builder().organizationId(orgId)
                .name("N1137 委員会 " + UUID.randomUUID()).status(CommitteeStatus.ACTIVE).createdBy(authorId).build();
        em.persist(committee);
        em.flush();
        return committee.getId();
    }

    /**
     * 実在するソーシャルプロフィールを作る（V4.005: user_id・handle 必須、handle は VARCHAR(30) かつ一意）。
     * blog_posts.social_profile_id の FK は未設定（V6.025 でコメントアウト）だが、実体を指させる。
     */
    private Long socialProfile(Long userId) {
        String handle = "n1137-" + UUID.randomUUID().toString().substring(0, 18);
        em.createNativeQuery("INSERT INTO user_social_profiles (user_id, handle, display_name, is_active, "
                        + "created_at, updated_at) VALUES (:u, :h, 'N1137', 1, NOW(), NOW())")
                .setParameter("u", userId).setParameter("h", handle).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM user_social_profiles WHERE handle = :h")
                .setParameter("h", handle).getSingleResult()).longValue();
    }

    private void feed(AnnouncementScopeType scope, Long scopeId, AnnouncementSourceType type, Long sourceId) {
        feedRepository.saveAndFlush(AnnouncementFeedEntity.builder()
                .scopeType(scope).scopeId(scopeId).sourceType(type).sourceId(sourceId).authorId(authorId)
                .titleCache("N1137 既存 " + key).excerptCache("抜粋")
                .visibility(AnnouncementVisibility.MEMBERS_AND_ABOVE).build());
    }

    private Long actorId(Actor actor) {
        return switch (actor) {
            case ADMIN -> adminId;
            case AUTHOR -> authorId;
            case NON_AUTHOR -> nonAuthorId;
            case SUPPORTER -> supporterId;
            case OTHER_TENANT_ADMIN_OWN_PATH -> otherAdminId;
            case OUTSIDER_VICTIM_PATH -> outsiderId;
        };
    }

    private Long ownScopeId(AnnouncementScopeType scope) {
        return scope == AnnouncementScopeType.TEAM ? teamId : orgId;
    }

    private Long foreignScopeId(AnnouncementScopeType scope) {
        return scope == AnnouncementScopeType.TEAM ? foreignTeamId : foreignOrgId;
    }

    /** 他テナント ADMIN は自分の所属スコープの path、それ以外（部外者を含む）は被害スコープの path に送る。 */
    private Long pathScopeId(Actor actor, AnnouncementScopeType scope) {
        if (actor == Actor.OTHER_TENANT_ADMIN_OWN_PATH) {
            return scope == AnnouncementScopeType.TEAM ? otherTeamId : otherOrgId;
        }
        return ownScopeId(scope);
    }

    private MockHttpServletRequestBuilder create(AnnouncementScopeType scope, Long scopeId, String sourceType,
                                                 long sourceId) {
        String path = scope == AnnouncementScopeType.TEAM
                ? "/api/v1/teams/{s}/announcements" : "/api/v1/organizations/{s}/announcements";
        return post(path, scopeId).contentType(MediaType.APPLICATION_JSON)
                .content("{\"sourceType\":\"%s\",\"sourceId\":%d}".formatted(sourceType, sourceId));
    }

    private MvcResult perform(Actor actor, MockHttpServletRequestBuilder request) throws Exception {
        em.flush();
        em.clear();
        // 実 Security フィルタ経由（JWT で認証。addFilters=false・SecurityContext の直接設定は使わない）
        SecurityContextHolder.clearContext();
        request.header("Authorization", "Bearer " + tokens.issueAccessToken(actorId(actor), List.of("MEMBER")));
        request.header("Accept-Language", "ja");
        MvcResult result = mockMvc.perform(request).andReturn();
        em.flush();
        return result;
    }

    private JsonNode json(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private String code(MvcResult result) throws Exception {
        return json(result).path("error").path("code").asText();
    }

    private String message(MvcResult result) throws Exception {
        return json(result).path("error").path("message").asText();
    }

    private long feedCount(String sourceType, Long sourceId) {
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM announcement_feeds "
                        + "WHERE source_type = :t AND source_id = :s")
                .setParameter("t", sourceType).setParameter("s", sourceId).getSingleResult()).longValue();
    }

    private Long insertTeam(String label) {
        String name = "CMP1137 チーム" + label + " " + key;
        em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                        + "created_at, updated_at) VALUES (:n, 'PUBLIC', 1, 0, 0, :s, NOW(), NOW())")
                .setParameter("n", name).setParameter("s", "c1137" + label + "-" + key).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :n")
                .setParameter("n", name).getSingleResult()).longValue();
    }

    private Long insertOrganization(String label) {
        String name = "CMP1137 組織" + label + " " + key;
        em.createNativeQuery("INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                        + "supporter_enabled, version, slug, created_at, updated_at) "
                        + "VALUES (:n, 'OTHER', 'PUBLIC', 'NONE', 1, 0, :s, NOW(), NOW())")
                .setParameter("n", name).setParameter("s", "c1137o" + label + "-" + key).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE name = :n")
                .setParameter("n", name).getSingleResult()).longValue();
    }

    private Long insertUser(String label) {
        String email = "c1137-" + label + "-" + key + "@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery("INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                        + "is_searchable, handle_searchable, contact_approval_required, online_visibility, "
                        + "dm_receive_from, encryption_key_version, locale, timezone, reporting_restricted, "
                        + "follow_list_visibility, care_notification_enabled, offline_only, created_at, updated_at) "
                        + "VALUES (:e, :emailLookup, 'C1137', 'テスト', 'C1137 テスト', 'ACTIVE', 1, 1, 1, 'NOBODY', 'ANYONE', 1, "
                        + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("e", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }
}
