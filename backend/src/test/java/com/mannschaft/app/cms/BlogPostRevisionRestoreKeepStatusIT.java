package com.mannschaft.app.cms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.entity.BlogPostRevisionEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261206-2116 リビジョン復元は「中身だけを戻し、状態は変えない」（試練）。
 *
 * <p>殿の裁可（2026-12-06）: 公開中（PUBLISHED）の記事をリビジョンから復元しても公開は止めない。題名・本文だけを
 * 選んだ版に戻し、公開日時（published_at・first_published_at）は保つ。上書き前の版はリビジョンに残す。
 * 他の状態（DRAFT・予約中 DRAFT・PENDING_REVIEW・PENDING_SELF_REVIEW・REJECTED・ARCHIVED・UNPUBLISHED）も
 * 状態・公開日時を変えない（PUT で中身を書き換えるのと同じ扱い）。version は必ず 1 進み、応答の audit.version も加算後。</p>
 *
 * <p>実 Security フィルタ・実 MySQL を通す。公開面は未ログインの公開 API（{@code /api/v1/public/teams/{teamId}/posts}）で確かめる。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261206-2116 リビジョン復元は状態を保つ（試練）")
class BlogPostRevisionRestoreKeepStatusIT extends AbstractMySqlIntegrationTest {

    private static final String POSTS = "/api/v1/blog/posts";
    private static final String RESTORE = POSTS + "/{id}/revisions/{revisionId}/restore";
    private static final String PUBLIC_POSTS = "/api/v1/public/teams/{teamId}/posts";
    private static final LocalDateTime ORIGINAL_PUBLISHED_AT = LocalDateTime.of(2026, 11, 1, 9, 30, 0);
    private static final LocalDateTime RESERVED_AT = LocalDateTime.of(2099, 1, 1, 9, 0, 0);
    private static final Instant FIRST_PUBLISHED_AT = Instant.parse("2026-11-01T00:30:00Z");
    private static final String OLD_TITLE = "旧題（版1）";
    private static final String OLD_BODY = "旧本文（版1）の中身";

    /** 復元を行う人。 */
    /** CMP-261207-0832: チーム記事を書けるのはスコープ管理者だけ（作者の MEMBER は不可）なので、ADMIN と MANAGE_CONTENT の DEPUTY_ADMIN で確かめる。 */
    enum Actor { TEAM_DEPUTY, TEAM_ADMIN }

    /** 公開中以外の、復元前後で保たれるべき状態。 */
    enum Kept {
        DRAFT(PostStatus.DRAFT, null, null),
        RESERVED_DRAFT(PostStatus.DRAFT, RESERVED_AT, null),
        PENDING_REVIEW(PostStatus.PENDING_REVIEW, null, null),
        PENDING_SELF_REVIEW(PostStatus.PENDING_SELF_REVIEW, null, null),
        REJECTED(PostStatus.REJECTED, null, null),
        ARCHIVED(PostStatus.ARCHIVED, ORIGINAL_PUBLISHED_AT, FIRST_PUBLISHED_AT),
        UNPUBLISHED(PostStatus.UNPUBLISHED, ORIGINAL_PUBLISHED_AT, FIRST_PUBLISHED_AT);

        final PostStatus status;
        final LocalDateTime publishedAt;
        final Instant firstPublishedAt;

        Kept(PostStatus status, LocalDateTime publishedAt, Instant firstPublishedAt) {
            this.status = status;
            this.publishedAt = publishedAt;
            this.firstPublishedAt = firstPublishedAt;
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @PersistenceContext
    private EntityManager em;

    private String key;
    private Long teamId;
    private Long authorId;
    private Long teamDeputyId;
    private Long teamAdminId;

    @BeforeEach
    void setUp() {
        key = UUID.randomUUID().toString().substring(0, 8);
        teamId = TeamOrgFixtureHelper.insertTeam(em, "復元のチーム", "blog-restore-team-" + key);
        authorId = saveUser("author");
        teamAdminId = saveUser("team-admin");
        MembershipTestHelper.insertMembership(em, authorId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, teamAdminId, "ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, teamAdminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        teamDeputyId = saveUser("team-deputy");
        MembershipTestHelper.insertUserRole(em, teamDeputyId, "DEPUTY_ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, teamDeputyId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.grantTeamDeputyPermission(em, teamDeputyId, teamId, "MANAGE_CONTENT");
        em.flush();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Actor.class)
    @DisplayName("AC-1: PUBLISHED を復元すると 200。PUBLISHED のまま、published_at・first_published_at 不変、題名・本文は選んだ版、version +1（応答の audit.version も加算後）")
    void ac1_公開中の記事は公開のまま中身だけ戻る(Actor actor) throws Exception {
        BlogPostEntity post = newPost(PostStatus.PUBLISHED, ORIGINAL_PUBLISHED_AT, FIRST_PUBLISHED_AT);
        BlogPostRevisionEntity revision = seedRevision(post.getId());
        int before = versionOf(post.getId());

        MvcResult res = perform(post(RESTORE, post.getId(), revision.getId()), actorId(actor));

        assertThat(res.getResponse().getStatus()).as(body(res)).isEqualTo(200);
        JsonNode data = json(res).path("data");
        assertThat(data.path("meta").path("status").asText()).isEqualTo("PUBLISHED");
        assertThat(data.path("content").path("title").asText()).isEqualTo(OLD_TITLE);
        assertThat(data.path("audit").path("version").asInt()).isEqualTo(before + 1);

        BlogPostEntity reloaded = em.find(BlogPostEntity.class, post.getId());
        assertThat(reloaded.getStatus()).isEqualTo(PostStatus.PUBLISHED);
        assertThat(reloaded.getPublishedAt()).isEqualTo(ORIGINAL_PUBLISHED_AT);
        assertThat(reloaded.getFirstPublishedAt()).isEqualTo(FIRST_PUBLISHED_AT);
        assertThat(reloaded.getTitle()).isEqualTo(OLD_TITLE);
        assertThat(reloaded.getBody()).isEqualTo(OLD_BODY);
        assertThat(versionOf(post.getId())).isEqualTo(before + 1);
    }

    @Test
    @DisplayName("AC-2: 復元前の公開版（題名・本文）が新しいリビジョンとして残り、リビジョン一覧 API にも出る")
    void ac2_復元前の公開版がリビジョンに残る() throws Exception {
        BlogPostEntity post = newPost(PostStatus.PUBLISHED, ORIGINAL_PUBLISHED_AT, FIRST_PUBLISHED_AT);
        String publishedTitle = post.getTitle();
        String publishedBody = post.getBody();
        BlogPostRevisionEntity revision = seedRevision(post.getId());

        MvcResult res = perform(post(RESTORE, post.getId(), revision.getId()), teamAdminId);
        assertThat(res.getResponse().getStatus()).as(body(res)).isEqualTo(200);

        List<Object[]> revisions = revisionRows(post.getId());
        assertThat(revisions).hasSize(2);
        Object[] newest = revisions.get(0);
        assertThat(((Number) newest[0]).intValue()).isEqualTo(2);
        assertThat(newest[1]).isEqualTo(publishedTitle);
        assertThat(newest[2]).isEqualTo(publishedBody);

        MvcResult list = perform(get(POSTS + "/{id}/revisions", post.getId()), teamAdminId);
        assertThat(list.getResponse().getStatus()).as(body(list)).isEqualTo(200);
        List<String> titles = new ArrayList<>();
        for (JsonNode item : json(list).path("data")) {
            titles.add(item.path("title").asText());
        }
        assertThat(titles).containsExactly(publishedTitle, OLD_TITLE);
    }

    @Test
    @DisplayName("AC-3: 復元後も未ログインの公開 API（一覧・詳細）に出続け、新しい中身（選んだ版の題名・本文）が見える")
    void ac3_公開APIで新しい中身が見える() throws Exception {
        BlogPostEntity post = newPost(PostStatus.PUBLISHED, ORIGINAL_PUBLISHED_AT, FIRST_PUBLISHED_AT);
        BlogPostRevisionEntity revision = seedRevision(post.getId());

        MvcResult res = perform(post(RESTORE, post.getId(), revision.getId()), teamAdminId);
        assertThat(res.getResponse().getStatus()).as(body(res)).isEqualTo(200);

        MvcResult list = perform(get(PUBLIC_POSTS, teamId), null);
        assertThat(list.getResponse().getStatus()).as(body(list)).isEqualTo(200);
        JsonNode item = null;
        for (JsonNode node : json(list).path("content")) {
            if (node.path("sourceId").asLong() == post.getId()) {
                item = node;
            }
        }
        assertThat(item).as("公開一覧に残る: " + body(list)).isNotNull();
        assertThat(item.path("title").asText()).isEqualTo(OLD_TITLE);

        MvcResult detail = perform(get(PUBLIC_POSTS + "/{postId}", teamId, post.getId()), null);
        assertThat(detail.getResponse().getStatus()).as(body(detail)).isEqualTo(200);
        JsonNode detailJson = json(detail);
        assertThat(detailJson.path("title").asText()).isEqualTo(OLD_TITLE);
        assertThat(detailJson.path("bodyHtml").asText()).contains(OLD_BODY);
    }

    @Test
    @DisplayName("AC-4: 今の中身と同じ版を復元しても version は 1 進み、PUBLISHED のまま（PUT と同じく常に加算）")
    void ac4_同じ中身の復元でもversionが進む() throws Exception {
        BlogPostEntity post = newPost(PostStatus.PUBLISHED, ORIGINAL_PUBLISHED_AT, FIRST_PUBLISHED_AT);
        BlogPostRevisionEntity same = BlogPostRevisionEntity.builder()
                .blogPostId(post.getId()).revisionNumber(1).title(post.getTitle()).body(post.getBody())
                .editorId(authorId).build();
        em.persist(same);
        em.flush();
        int before = versionOf(post.getId());

        MvcResult res = perform(post(RESTORE, post.getId(), same.getId()), teamAdminId);

        assertThat(res.getResponse().getStatus()).as(body(res)).isEqualTo(200);
        assertThat(json(res).path("data").path("audit").path("version").asInt()).isEqualTo(before + 1);
        assertThat(versionOf(post.getId())).isEqualTo(before + 1);
        assertThat(em.find(BlogPostEntity.class, post.getId()).getStatus()).isEqualTo(PostStatus.PUBLISHED);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Kept.class)
    @DisplayName("AC-5: PUBLISHED 以外も復元で状態・公開日時を変えない。題名・本文は選んだ版、version +1、上書き前の版がリビジョンに残る")
    void ac5_他の状態も復元で状態を保つ(Kept kept) throws Exception {
        BlogPostEntity post = newPost(kept.status, kept.publishedAt, kept.firstPublishedAt);
        String beforeTitle = post.getTitle();
        BlogPostRevisionEntity revision = seedRevision(post.getId());
        int before = versionOf(post.getId());

        MvcResult res = perform(post(RESTORE, post.getId(), revision.getId()), teamAdminId);

        assertThat(res.getResponse().getStatus()).as(body(res)).isEqualTo(200);
        assertThat(json(res).path("data").path("meta").path("status").asText()).isEqualTo(kept.status.name());
        BlogPostEntity reloaded = em.find(BlogPostEntity.class, post.getId());
        assertThat(reloaded.getStatus()).isEqualTo(kept.status);
        assertThat(reloaded.getPublishedAt()).isEqualTo(kept.publishedAt);
        assertThat(reloaded.getFirstPublishedAt()).isEqualTo(kept.firstPublishedAt);
        assertThat(reloaded.getTitle()).isEqualTo(OLD_TITLE);
        assertThat(reloaded.getBody()).isEqualTo(OLD_BODY);
        assertThat(versionOf(post.getId())).isEqualTo(before + 1);
        List<Object[]> revisions = revisionRows(post.getId());
        assertThat(revisions).hasSize(2);
        assertThat(revisions.get(0)[1]).isEqualTo(beforeTitle);
    }

    // ── ヘルパー ──

    private Long actorId(Actor actor) {
        return actor == Actor.TEAM_DEPUTY ? teamDeputyId : teamAdminId;
    }

    private BlogPostRevisionEntity seedRevision(Long postId) {
        BlogPostRevisionEntity revision = BlogPostRevisionEntity.builder()
                .blogPostId(postId).revisionNumber(1).title(OLD_TITLE).body(OLD_BODY).editorId(authorId).build();
        em.persist(revision);
        em.flush();
        return revision;
    }

    private MvcResult perform(MockHttpServletRequestBuilder request, Long viewer) throws Exception {
        MvcResult result = mockMvc.perform(viewer == null ? request : request.with(user(viewer.toString())))
                .andReturn();
        em.flush();
        em.clear();
        return result;
    }

    private JsonNode json(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString();
    }

    private int versionOf(Long postId) {
        return ((Number) em.createNativeQuery("SELECT version FROM blog_posts WHERE id = :id")
                .setParameter("id", postId).getSingleResult()).intValue();
    }

    /** 新しい番号順の [revision_number, title, body]。 */
    @SuppressWarnings("unchecked")
    private List<Object[]> revisionRows(Long postId) {
        return em.createNativeQuery("SELECT revision_number, title, body FROM blog_post_revisions "
                        + "WHERE blog_post_id = :id ORDER BY revision_number DESC")
                .setParameter("id", postId).getResultList();
    }

    private BlogPostEntity newPost(PostStatus status, LocalDateTime publishedAt, Instant firstPublishedAt) {
        String slug = "restore-" + UUID.randomUUID();
        BlogPostEntity post = BlogPostEntity.builder()
                .teamId(teamId).authorId(authorId)
                .title("公開版の題 " + slug).slug(slug).body("公開版の本文 " + slug)
                .postType(PostType.BLOG).visibility(Visibility.PUBLIC).status(status)
                .publishedAt(publishedAt)
                .firstPublishedAt(firstPublishedAt).firstPublishedAuthorUserId(firstPublishedAt == null ? null : authorId)
                .readingTimeMinutes((short) 1)
                .build();
        em.persist(post);
        em.flush();
        return post;
    }

    private Long saveUser(String role) {
        UserEntity entity = UserEntity.builder().email("blog-restore-" + role + "-" + key + "@example.com")
                .lastName("試練").firstName(role).displayName("復元 " + role).isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(entity);
        return entity.getId();
    }
}
