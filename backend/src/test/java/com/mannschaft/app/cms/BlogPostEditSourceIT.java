package com.mannschaft.app.cms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.cms.entity.BlogMediaUploadEntity;
import com.mannschaft.app.cms.entity.BlogPostEntity;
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
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261202-1046 ブログ編集用の取得 API（{@code GET /api/v1/blog/posts/{id}/edit-source}）の試練。
 *
 * <p>編集画面は従来、作者限定の {@code GET /users/me/blog/posts/{id}} で記事を取得していたため、
 * 書込 API（PUT）は通るスコープ ADMIN が他人の記事の編集画面へ届かなかった。取得も書込の門
 * （{@code BlogPostViewAccessGuard#assertWritableOrHide}）に揃える。</p>
 *
 * <p>判定: 作者本人・スコープ ADMIN は 200（生の本文と楽観ロック用 version を返す）。書込できない者は
 * 閲覧不可なら不存在と同一の 404 CMS_001、閲覧可なら 403 COMMON_002（書込系と同じ流儀）。
 * 未ログインは 401、論理削除済みは 404。実 Security フィルタ・実 F00 Resolver・実 MySQL を通す。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261202-1046 ブログ編集用取得 API（試練）")
class BlogPostEditSourceIT extends AbstractMySqlIntegrationTest {

    private static final String EDIT_SOURCE = "/api/v1/blog/posts/{id}/edit-source";
    private static final long MISSING_ID = 999_999_999L;

    enum Scope { TEAM, ORGANIZATION }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @PersistenceContext
    private EntityManager em;

    private String key;
    private Long teamId;
    private Long orgId;
    private Long otherTeamId;
    private Long otherOrgId;
    private Long authorId;
    private Long memberId;
    private Long teamAdminId;
    private Long teamDeputyId;
    private Long orgDeputyId;
    private Long sysAdminId;
    private Long orgAdminId;
    private Long foreignAdminId;
    private Long foreignId;

    @BeforeEach
    void setUp() {
        key = UUID.randomUUID().toString().substring(0, 8);
        teamId = TeamOrgFixtureHelper.insertTeam(em, "編集取得のチーム", "blog-es-team-" + key);
        orgId = TeamOrgFixtureHelper.insertOrganization(em, "編集取得の組織", "blog-es-org-" + key);
        otherTeamId = TeamOrgFixtureHelper.insertTeam(em, "他テナントのチーム", "blog-es-other-team-" + key);
        otherOrgId = TeamOrgFixtureHelper.insertOrganization(em, "他テナントの組織", "blog-es-other-org-" + key);

        authorId = saveUser("author");
        memberId = saveUser("member");
        teamAdminId = saveUser("team-admin");
        teamDeputyId = saveUser("team-deputy");
        orgDeputyId = saveUser("org-deputy");
        sysAdminId = saveUser("sysadmin");
        orgAdminId = saveUser("org-admin");
        foreignAdminId = saveUser("foreign-admin");
        foreignId = saveUser("foreign");

        for (Long user : List.of(authorId, memberId)) {
            MembershipTestHelper.insertMembership(em, user, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, user, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertUserRole(em, teamAdminId, "ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, teamAdminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, orgAdminId, "ADMIN", null, orgId);
        MembershipTestHelper.insertMembership(em, orgAdminId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);

        // ロールは MembershipTestHelper 経由で付与する（roles / user_roles へ直接書かない）
        MembershipTestHelper.insertUserRole(em, teamDeputyId, "DEPUTY_ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, teamDeputyId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        // CMP-261207-0832: DEPUTY_ADMIN が書けるのは MANAGE_CONTENT を持つときだけ
        MembershipTestHelper.grantTeamDeputyPermission(em, teamDeputyId, teamId, "MANAGE_CONTENT");
        MembershipTestHelper.insertUserRole(em, orgDeputyId, "DEPUTY_ADMIN", null, orgId);
        MembershipTestHelper.insertMembership(em, orgDeputyId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.grantOrganizationDeputyPermission(em, orgDeputyId, orgId, "MANAGE_CONTENT");
        // SYSTEM_ADMIN だけを持つ人（スコープの user_roles は無い）
        MembershipTestHelper.insertUserRole(em, sysAdminId, "SYSTEM_ADMIN", null, null);

        MembershipTestHelper.insertUserRole(em, foreignAdminId, "ADMIN", otherTeamId, null);
        MembershipTestHelper.insertMembership(em, foreignAdminId, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, foreignAdminId, "ADMIN", null, otherOrgId);
        MembershipTestHelper.insertMembership(em, foreignAdminId, ScopeType.ORGANIZATION, otherOrgId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, foreignId, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, foreignId, ScopeType.ORGANIZATION, otherOrgId, RoleKind.MEMBER);
        em.flush();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("CMP-261207-0832: 作者本人でも MEMBER はチーム・組織の記事を取得できない（自分の下書きは閲覧できるので 403 COMMON_002）。本文は返さない")
    void 作者のMEMBERは403(Scope scope) throws Exception {
        BlogPostEntity draft = newPost(scope, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
        MvcResult res = perform(draft.getId(), authorId);
        assertThat(res.getResponse().getStatus()).isEqualTo(403);
        assertThat(code(res)).isEqualTo("COMMON_002");
        assertThat(res.getResponse().getContentAsString()).doesNotContain(draft.getBody());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("そのスコープの ADMIN は他人の下書きでも 200（F00 上は閲覧不可でも編集用には取れる）")
    void スコープ管理者は他人の下書きを取得できる(Scope scope) throws Exception {
        BlogPostEntity draft = newPost(scope, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
        Long admin = scope == Scope.TEAM ? teamAdminId : orgAdminId;
        JsonNode json = assertOk(draft, admin);
        assertThat(json.path("data").path("content").path("body").asText()).isEqualTo(draft.getBody());
        assertThat(json.path("data").path("audit").path("version").isNumber()).isTrue();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("同スコープの一般メンバー・他テナントの一般・他スコープ ADMIN は他人の下書きで 404 CMS_001（不存在と同一）")
    void 書込できない者は下書きで404(Scope scope) throws Exception {
        BlogPostEntity draft = newPost(scope, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
        for (Long viewer : List.of(memberId, foreignId, foreignAdminId)) {
            MvcResult res = perform(draft.getId(), viewer);
            assertThat(res.getResponse().getStatus()).as("viewer=%s", viewer).isEqualTo(404);
            assertThat(code(res)).isEqualTo("CMS_001");
            assertThat(res.getResponse().getContentAsString()).doesNotContain(draft.getBody());
        }
        MvcResult missing = perform(MISSING_ID, memberId);
        assertThat(missing.getResponse().getStatus()).isEqualTo(404);
        assertThat(code(missing)).isEqualTo("CMS_001");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("閲覧はできるが書込できない者（同スコープ一般メンバーの公開記事）は 403 COMMON_002（書込系と同じ流儀）。本文は返さない")
    void 閲覧可で書込不可は403(Scope scope) throws Exception {
        BlogPostEntity published = newPost(scope, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED);
        MvcResult res = perform(published.getId(), memberId);
        assertThat(res.getResponse().getStatus()).isEqualTo(403);
        assertThat(code(res)).isEqualTo("COMMON_002");
        assertThat(res.getResponse().getContentAsString()).doesNotContain(published.getBody());
    }

    @Test
    @DisplayName("個人ブログ: 作者本人は 200、他人は 404")
    void 個人ブログは作者のみ() throws Exception {
        BlogPostEntity personal = save(null, null, authorId, Visibility.PRIVATE, PostStatus.DRAFT);
        assertOk(personal, authorId);
        for (Long viewer : List.of(memberId, teamAdminId, foreignAdminId)) {
            MvcResult res = perform(personal.getId(), viewer);
            assertThat(res.getResponse().getStatus()).as("viewer=%s", viewer).isEqualTo(404);
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("そのスコープの DEPUTY_ADMIN（MANAGE_CONTENT）は他人の下書きでも 200")
    void 副管理者は他人の下書きを取得できる(Scope scope) throws Exception {
        BlogPostEntity draft = newPost(scope, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
        assertOk(draft, scope == Scope.TEAM ? teamDeputyId : orgDeputyId);
    }

    @Test
    @DisplayName("組織の ADMIN は、配下のチームの記事を取得できない（canWrite はチームのロールだけで判定する）")
    void 組織管理者は配下チームの記事を取得できない() throws Exception {
        TeamOrgFixtureHelper.insertTeamOrgMembership(em, teamId, orgId, "ACTIVE", LocalDateTime.now().minusDays(1));
        em.flush();
        BlogPostEntity draft = newPost(Scope.TEAM, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
        MvcResult res = perform(draft.getId(), orgAdminId);
        assertThat(res.getResponse().getStatus()).isEqualTo(404);
        assertThat(code(res)).isEqualTo("CMS_001");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("SYSTEM_ADMIN だけを持つ人（スコープの ADMIN ではない）は 200 にならず、部外者と同じく不在と同じ 404 CMS_001"
            + "（docs/security/03 §3.6: 所属の無い SYSTEM_ADMIN は下書きを閲覧できない。素通しは戦役 Z-A PR4 で撤去）")
    void システム管理者だけでは取得できない(Scope scope) throws Exception {
        BlogPostEntity draft = newPost(scope, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
        MvcResult res = perform(draft.getId(), sysAdminId);
        MvcResult missing = perform(MISSING_ID, sysAdminId);
        assertThat(res.getResponse().getStatus()).isEqualTo(404);
        assertThat(code(res)).isEqualTo("CMS_001");
        assertThat(res.getResponse().getContentAsString()).doesNotContain(draft.getBody());
        assertThat(res.getResponse().getStatus()).isEqualTo(missing.getResponse().getStatus());
        // 不在 ID と本文全体（code・message・fieldErrors）まで完全一致させ、存在を漏らさないことを固定する
        assertThat(res.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8))
                .isEqualTo(missing.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("アーカイブ済みのチームでも、チーム ADMIN は取得できる（PUT と同じ扱い）。作者の MEMBER はチームを閲覧できず 404")
    void アーカイブ済みチームでも管理者は取得できる() throws Exception {
        BlogPostEntity draft = newPost(Scope.TEAM, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
        em.createNativeQuery("UPDATE teams SET archived_at = NOW() WHERE id = :id")
                .setParameter("id", teamId).executeUpdate();
        em.flush();
        em.clear();
        MvcResult author = perform(draft.getId(), authorId);
        assertThat(author.getResponse().getStatus()).isEqualTo(404);
        assertThat(code(author)).isEqualTo("CMS_001");
        assertOk(draft, teamAdminId);
    }

    @Test
    @DisplayName("未ログインは 401")
    void 未ログインは401() throws Exception {
        BlogPostEntity draft = newPost(Scope.TEAM, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
        assertThat(perform(draft.getId(), null).getResponse().getStatus()).isEqualTo(401);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("論理削除された記事は作者・ADMIN でも 404")
    void 論理削除済みは404(Scope scope) throws Exception {
        BlogPostEntity draft = newPost(scope, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
        em.createNativeQuery("UPDATE blog_posts SET deleted_at = NOW() WHERE id = :id")
                .setParameter("id", draft.getId()).executeUpdate();
        em.flush();
        em.clear();
        Long admin = scope == Scope.TEAM ? teamAdminId : orgAdminId;
        for (Long viewer : List.of(authorId, admin)) {
            MvcResult res = perform(draft.getId(), viewer);
            assertThat(res.getResponse().getStatus()).as("viewer=%s", viewer).isEqualTo(404);
            assertThat(code(res)).isEqualTo("CMS_001");
        }
    }

    // ── ヘルパー ──

    private JsonNode assertOk(BlogPostEntity post, Long viewer) throws Exception {
        MvcResult res = perform(post.getId(), viewer);
        assertThat(res.getResponse().getStatus()).as("viewer=%s", viewer).isEqualTo(200);
        JsonNode json = objectMapper.readTree(res.getResponse().getContentAsString());
        // 編集経路は署名 URL を解決しない（編集して保存すると期限付き URL が本文へ永続保存され、画像が壊れるため）
        String body = json.path("data").path("content").path("body").asText();
        assertThat(body).isEqualTo(post.getBody());
        assertThat(body).contains("![画像](blog/").doesNotContain("X-Amz-").doesNotContain("http");
        return json;
    }

    private MvcResult perform(long postId, Long viewer) throws Exception {
        var request = get(EDIT_SOURCE, postId);
        return mockMvc.perform(viewer == null ? request : request.with(user(viewer.toString()))).andReturn();
    }

    private String code(MvcResult result) throws Exception {
        JsonNode node = objectMapper.readTree(result.getResponse().getContentAsString()).path("error").path("code");
        return node.isMissingNode() || node.isNull() ? null : node.asText();
    }

    private BlogPostEntity newPost(Scope scope, Visibility visibility, PostStatus status) {
        return save(scope == Scope.TEAM ? teamId : null, scope == Scope.ORGANIZATION ? orgId : null, null,
                visibility, status);
    }

    private BlogPostEntity save(Long team, Long org, Long user, Visibility visibility, PostStatus status) {
        String slug = "es-" + UUID.randomUUID();
        BlogPostEntity post = BlogPostEntity.builder()
                .teamId(team).organizationId(org).userId(user).authorId(authorId)
                .title("編集記事 " + slug).slug(slug).body(rawBody(team, org, user, slug))
                .postType(PostType.BLOG).visibility(visibility).status(status)
                .readingTimeMinutes((short) 1)
                .build();
        em.persist(post);
        em.flush();
        registerUpload(post, team, org, user, slug);
        return post;
    }

    /**
     * {@code BlogBodyMediaResolver} のパターン（{@code ![..](blog/...)}）に一致し、{@code blog_media_uploads} 台帳に載る
     * 本文。表示経路なら署名 URL へ置換される形で、編集用取得は置換せず生のキーのまま返すこと（AC-2）を確かめる。
     */
    private String rawBody(Long team, Long org, Long user, String slug) {
        return "生の本文 ![画像](" + mediaKey(team, org, user, slug) + ")";
    }

    private String mediaKey(Long team, Long org, Long user, String slug) {
        if (team != null) {
            return "blog/team/" + team + "/" + slug + ".png";
        }
        if (org != null) {
            return "blog/organization/" + org + "/" + slug + ".png";
        }
        return "blog/user/" + user + "/" + slug + ".png";
    }

    private void registerUpload(BlogPostEntity post, Long team, Long org, Long user, String slug) {
        em.persist(BlogMediaUploadEntity.builder()
                .blogPostId(post.getId()).uploaderId(authorId)
                .scopeType(team != null ? "TEAM" : org != null ? "ORGANIZATION" : "USER")
                .scopeId(team != null ? team : org != null ? org : user)
                .s3Key(mediaKey(team, org, user, slug)).fileSize(1L).contentType("image/png")
                .createdAt(LocalDateTime.now())
                .build());
        em.flush();
    }

    private Long saveUser(String role) {
        UserEntity entity = UserEntity.builder().email("blog-es-" + role + "-" + key + "@example.com")
                .lastName("試練").firstName(role).displayName("編集取得 " + role).isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(entity);
        return entity.getId();
    }
}
