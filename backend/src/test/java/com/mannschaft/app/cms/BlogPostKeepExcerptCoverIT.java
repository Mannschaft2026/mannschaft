package com.mannschaft.app.cms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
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
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.test.context.transaction.BeforeTransaction;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261204-1335 ブログ編集の保存で要約（excerpt）・カバー画像（coverImageUrl）が NULL で消える不具合の試練。
 *
 * <p>部分更新の意味: PUT・自動保存で、リクエストに含まれない（null / 欠落）excerpt・coverImageUrl は「変更なし」として保持する。
 * 空文字（空白のみを含む）は「明示的に消す」を意味し、NULL として保存する。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261204-1335 ブログ保存で要約・カバー画像を保持する（試練）")
class BlogPostKeepExcerptCoverIT extends AbstractMySqlIntegrationTest {

    private static final String POSTS = "/api/v1/blog/posts";
    private static final String MY_POSTS = "/api/v1/users/me/blog/posts";
    private static final String EXCERPT = "元の要約";
    private static final String COVER = "blog/cover/original.png";

    enum Scope { TEAM, ORGANIZATION, PERSONAL }

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @PersistenceContext
    private EntityManager em;

    private String key;
    private Long teamId;
    private Long orgId;
    private Long authorId;
    private Long teamAdminId;
    private Long orgAdminId;

    @Autowired private PlatformTransactionManager transactionManager;

    @BeforeTransaction
    void createCommittedScopes() {
        key = UUID.randomUUID().toString().substring(0, 8);
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            teamId = TeamOrgFixtureHelper.insertTeam(em, "保持のチーム", "blog-kp-team-" + key);
            orgId = TeamOrgFixtureHelper.insertOrganization(em, "保持の組織", "blog-kp-org-" + key);
        });
    }

    @AfterTransaction
    void deleteCommittedScopes() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            deleteParent("TEAM", "teams", teamId);
            deleteParent("ORGANIZATION", "organizations", orgId);
        });
    }

    private void deleteParent(String kind, String table, Long id) {
        if (id != null) {
            ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, kind, id);
            em.createNativeQuery("DELETE FROM " + table + " WHERE id = :id").setParameter("id", id).executeUpdate();
        }
    }

    @BeforeEach
    void setUp() {
        authorId = saveUser("author");
        teamAdminId = saveUser("team-admin");
        orgAdminId = saveUser("org-admin");
        MembershipTestHelper.insertMembership(em, authorId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, authorId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, teamAdminId, "ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, teamAdminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, orgAdminId, "ADMIN", null, orgId);
        MembershipTestHelper.insertMembership(em, orgAdminId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        em.flush();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("書ける者（個人は作者、チーム・組織はスコープ管理者。CMP-261207-0832）: title/body/version だけの PUT は excerpt・cover を保持する")
    void 作者のPUTは要約とカバーを保持する(Scope scope) throws Exception {
        BlogPostEntity post = newPost(scope);
        assertThat(putPost(scope, post, minimalPut(post), writer(scope)).getResponse().getStatus()).isEqualTo(200);
        assertKept(post);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Scope.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("スコープ ADMIN: title/body/version だけの PUT は excerpt・cover を保持する")
    void 管理者のPUTは要約とカバーを保持する(Scope scope) throws Exception {
        BlogPostEntity post = newPost(scope);
        Long admin = scope == Scope.TEAM ? teamAdminId : orgAdminId;
        assertThat(putPost(scope, post, minimalPut(post), admin).getResponse().getStatus()).isEqualTo(200);
        assertKept(post);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("作者・管理者: 自動保存（title/body/version）も excerpt・cover を保持する")
    void 自動保存は要約とカバーを保持する(Scope scope) throws Exception {
        // CMP-261207-0832: チーム・組織の記事を書けるのはスコープ管理者だけ（作者の MEMBER は不可）
        List<Long> viewers = List.of(writer(scope));
        for (Long viewer : viewers) {
            BlogPostEntity post = newPost(scope);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("title", "自動保存題");
            body.put("body", "自動保存本文");
            body.put("version", post.getVersion());
            MvcResult res = mockMvc.perform(patch(POSTS + "/{id}/auto-save", post.getId())
                    .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body))
                    .with(user(viewer.toString()))).andReturn();
            assertThat(res.getResponse().getStatus()).isEqualTo(200);
            assertKept(post);
        }
    }

    @Test
    @DisplayName("値を送れば更新される（要約・カバーの変更）")
    void 送った値は更新される() throws Exception {
        BlogPostEntity post = newPost(Scope.TEAM);
        Map<String, Object> body = minimalPut(post);
        body.put("excerpt", "新しい要約");
        body.put("coverImageUrl", "blog/cover/new.png");
        assertThat(putPost(Scope.TEAM, post, body, teamAdminId).getResponse().getStatus()).isEqualTo(200);
        assertThat(column(post, "excerpt")).isEqualTo("新しい要約");
        assertThat(column(post, "cover_image_url")).isEqualTo("blog/cover/new.png");
    }

    @Test
    @DisplayName("自動保存で excerpt に空文字を送ると消える（NULL）。cover は常に保持")
    void 自動保存の空文字は要約を消す() throws Exception {
        BlogPostEntity post = newPost(Scope.TEAM);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("title", "自動保存題");
        body.put("body", "自動保存本文");
        body.put("excerpt", "");
        body.put("version", post.getVersion());
        MvcResult res = mockMvc.perform(patch(POSTS + "/{id}/auto-save", post.getId())
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body))
                .with(user(teamAdminId.toString()))).andReturn();
        assertThat(res.getResponse().getStatus()).isEqualTo(200);
        assertThat(column(post, "excerpt")).isNull();
        assertThat(column(post, "cover_image_url")).isEqualTo(COVER);
    }

    @Test
    @DisplayName("PUT で excerpt が空白のみ（\"   \"）なら NULL")
    void PUTの空白のみ要約はNULL() throws Exception {
        BlogPostEntity post = newPost(Scope.TEAM);
        Map<String, Object> body = minimalPut(post);
        body.put("excerpt", "   ");
        assertThat(putPost(Scope.TEAM, post, body, teamAdminId).getResponse().getStatus()).isEqualTo(200);
        assertThat(column(post, "excerpt")).isNull();
        assertThat(column(post, "cover_image_url")).isEqualTo(COVER);
    }

    @Test
    @DisplayName("空文字（空白のみ含む）を送ると明示的に消える（NULL 保存）。応答も null")
    void 空文字は明示的消去() throws Exception {
        BlogPostEntity post = newPost(Scope.TEAM);
        Map<String, Object> body = minimalPut(post);
        body.put("excerpt", "");
        body.put("coverImageUrl", "   ");
        MvcResult res = putPost(Scope.TEAM, post, body, teamAdminId);
        assertThat(res.getResponse().getStatus()).isEqualTo(200);
        JsonNode content = objectMapper.readTree(res.getResponse().getContentAsString()).path("data").path("content");
        assertThat(content.path("excerpt").isNull() || content.path("excerpt").isMissingNode()).isTrue();
        assertThat(column(post, "excerpt")).isNull();
        assertThat(column(post, "cover_image_url")).isNull();
    }

    private void assertKept(BlogPostEntity post) {
        assertThat(column(post, "excerpt")).isEqualTo(EXCERPT);
        assertThat(column(post, "cover_image_url")).isEqualTo(COVER);
    }

    private String column(BlogPostEntity post, String col) {
        em.flush();
        Object v = em.createNativeQuery("SELECT " + col + " FROM blog_posts WHERE id = :id")
                .setParameter("id", post.getId()).getSingleResult();
        return v == null ? null : v.toString();
    }

    private Map<String, Object> minimalPut(BlogPostEntity post) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("title", "更新題");
        body.put("body", "更新本文");
        body.put("version", post.getVersion());
        return body;
    }

    private MvcResult putPost(Scope scope, BlogPostEntity post, Map<String, Object> body, Long viewer) throws Exception {
        String base = scope == Scope.PERSONAL ? MY_POSTS : POSTS;
        return mockMvc.perform(put(base + "/{id}", post.getId())
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body))
                .with(user(viewer.toString()))).andReturn();
    }

    private BlogPostEntity newPost(Scope scope) {
        String slug = "kp-" + UUID.randomUUID();
        BlogPostEntity post = BlogPostEntity.builder()
                .teamId(scope == Scope.TEAM ? teamId : null)
                .organizationId(scope == Scope.ORGANIZATION ? orgId : null)
                .userId(scope == Scope.PERSONAL ? authorId : null)
                .authorId(authorId)
                .title("保持記事").slug(slug).body("本文")
                .excerpt(EXCERPT).coverImageUrl(COVER)
                .postType(PostType.BLOG).visibility(Visibility.MEMBERS_ONLY).status(PostStatus.DRAFT)
                .readingTimeMinutes((short) 1)
                .build();
        em.persist(post);
        em.flush();
        return post;
    }

    private Long saveUser(String role) {
        UserEntity entity = UserEntity.builder().email("blog-kp-" + role + "-" + key + "@example.com")
                .lastName("試練").firstName(role).displayName("保持 " + role).isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(entity);
        return entity.getId();
    }

    /** 記事を書ける者（個人記事は作者、チーム・組織の記事はスコープ管理者。CMP-261207-0832）。 */
    private Long writer(Scope scope) {
        return switch (scope) {
            case PERSONAL -> authorId;
            case TEAM -> teamAdminId;
            case ORGANIZATION -> orgAdminId;
        };
    }
}
