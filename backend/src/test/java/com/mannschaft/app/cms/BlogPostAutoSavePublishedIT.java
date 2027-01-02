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
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261206-0729 公開中（PUBLISHED・ARCHIVED）のブログ記事への自動保存を拒否する（試練）。
 *
 * <p>自動保存（{@code PATCH /api/v1/blog/posts/{id}/auto-save}）は下書きの保存であり、公開側に出る状態の記事では
 * 409 {@code CMS_030} を返して記事・version・リビジョン・本文メディアの紐付けを一切変えない。判定の順序は
 * 「書込の門（404/403）→ version 照合（409 CMS_009）→ 状態の確認（409 CMS_030）」。公開中の記事の更新は明示の PUT だけで、
 * PUT は編集前の公開版をリビジョンに残す。実 Security フィルタ・実 MySQL を通す。</p>
 *
 * <p>CMP-261207-0832（掲載申請モデル PR1）以降、チーム・組織の記事へ書けるのはスコープの ADMIN と {@code MANAGE_CONTENT} を
 * 持つ DEPUTY_ADMIN だけ（作者本人でも MEMBER は書込の門で 403/404）。そのため「書き込める人」は記事のスコープごとに
 * {@link #writerOf}（チーム → チーム ADMIN、組織 → 組織 ADMIN、個人 → 作者本人）で選び、DEPUTY_ADMIN には
 * {@code MANAGE_CONTENT} を付ける（試験用 DB には DEPUTY_ADMIN×MANAGE_CONTENT の既定行が無いため明示する）。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261206-0729 公開中のブログ記事への自動保存（試練）")
class BlogPostAutoSavePublishedIT extends AbstractMySqlIntegrationTest {

    private static final String POSTS = "/api/v1/blog/posts";
    private static final String MY_POSTS = "/api/v1/users/me/blog/posts";
    private static final long MISSING_ID = 999_999_999L;
    private static final String NEW_TITLE = "書きかけの題名";
    private static final String NEW_BODY = "書きかけの本文";

    enum Scope { TEAM, ORGANIZATION, PERSONAL }

    /** スコープ管理者（チーム・組織）。 */
    enum Manager { ADMIN, DEPUTY_ADMIN }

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
    private Long memberId;
    private Long teamAdminId;
    private Long orgAdminId;
    private Long teamDeputyId;
    private Long orgDeputyId;
    private Long foreignAdminId;
    private Long foreignId;

    @Autowired private PlatformTransactionManager transactionManager;
    private Long otherTeamId;
    private Long otherOrgId;

    private void createCommittedScopes() {
        key = UUID.randomUUID().toString().substring(0, 8);
        var transaction = new TransactionTemplate(transactionManager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.executeWithoutResult(status -> {
            teamId = TeamOrgFixtureHelper.insertTeam(em, "自動保存のチーム", "blog-as-team-" + key);
            orgId = TeamOrgFixtureHelper.insertOrganization(em, "自動保存の組織", "blog-as-org-" + key);
            otherTeamId = TeamOrgFixtureHelper.insertTeam(em, "他テナントのチーム", "blog-as-other-team-" + key);
            otherOrgId = TeamOrgFixtureHelper.insertOrganization(em, "他テナントの組織", "blog-as-other-org-" + key);
        });
    }

    @AfterEach
    void deleteCommittedScopes() {
        if (TestTransaction.isActive()) {
            TestTransaction.flagForRollback();
            TestTransaction.end();
        }
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            deleteParent("TEAM", "teams", teamId);
            deleteParent("ORGANIZATION", "organizations", orgId);
            deleteParent("TEAM", "teams", otherTeamId);
            deleteParent("ORGANIZATION", "organizations", otherOrgId);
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
        createCommittedScopes();

        authorId = saveUser("author");
        memberId = saveUser("member");
        teamAdminId = saveUser("team-admin");
        orgAdminId = saveUser("org-admin");
        teamDeputyId = saveUser("team-deputy");
        orgDeputyId = saveUser("org-deputy");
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
        MembershipTestHelper.insertUserRole(em, teamDeputyId, "DEPUTY_ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, teamDeputyId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, orgDeputyId, "DEPUTY_ADMIN", null, orgId);
        MembershipTestHelper.insertMembership(em, orgDeputyId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        // CMP-261207-0832: スコープ管理者として書けるのは MANAGE_CONTENT を持つ DEPUTY_ADMIN だけ
        MembershipTestHelper.grantTeamDeputyPermission(em, teamDeputyId, teamId, "MANAGE_CONTENT");
        MembershipTestHelper.grantOrganizationDeputyPermission(em, orgDeputyId, orgId, "MANAGE_CONTENT");

        MembershipTestHelper.insertUserRole(em, foreignAdminId, "ADMIN", otherTeamId, null);
        MembershipTestHelper.insertMembership(em, foreignAdminId, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, foreignAdminId, "ADMIN", null, otherOrgId);
        MembershipTestHelper.insertMembership(em, foreignAdminId, ScopeType.ORGANIZATION, otherOrgId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, foreignId, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, foreignId, ScopeType.ORGANIZATION, otherOrgId, RoleKind.MEMBER);
        em.flush();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-1〜AC-3: 公開中・アーカイブ済みは 409 CMS_030 で何も変えない
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("公開中・アーカイブ済みの記事への自動保存は 409 CMS_030（AC-1〜AC-3）")
    class Rejected {

        @ParameterizedTest(name = "{0}")
        @EnumSource(Scope.class)
        @DisplayName("AC-1: PUBLISHED の記事に書き込める人（個人は作者、チーム・組織はスコープ ADMIN）が version 一致の自動保存 → 409 CMS_030・記事/版/メディア不変")
        void ac1_公開中は作者でも409(Scope scope) throws Exception {
            BlogPostEntity post = newPost(scope, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED);
            assertRejected(post, writerOf(post));
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(Scope.class)
        @DisplayName("AC-3: ARCHIVED の記事に書き込める人（個人は作者、チーム・組織はスコープ ADMIN）が version 一致の自動保存 → 409 CMS_030・記事/版/メディア不変")
        void ac3_アーカイブ済みも作者でも409(Scope scope) throws Exception {
            BlogPostEntity post = newPost(scope, Visibility.MEMBERS_ONLY, PostStatus.ARCHIVED);
            assertRejected(post, writerOf(post));
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(Manager.class)
        @DisplayName("AC-2/AC-3: チームの ADMIN・DEPUTY_ADMIN（MANAGE_CONTENT）でも PUBLISHED・ARCHIVED は 409 CMS_030")
        void ac2_チーム管理者も409(Manager manager) throws Exception {
            Long viewer = manager == Manager.ADMIN ? teamAdminId : teamDeputyId;
            assertRejected(newPost(Scope.TEAM, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED), viewer);
            assertRejected(newPost(Scope.TEAM, Visibility.MEMBERS_ONLY, PostStatus.ARCHIVED), viewer);
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(Manager.class)
        @DisplayName("AC-2/AC-3: 組織の ADMIN・DEPUTY_ADMIN（MANAGE_CONTENT）でも PUBLISHED・ARCHIVED は 409 CMS_030")
        void ac2_組織管理者も409(Manager manager) throws Exception {
            Long viewer = manager == Manager.ADMIN ? orgAdminId : orgDeputyId;
            assertRejected(newPost(Scope.ORGANIZATION, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED), viewer);
            assertRejected(newPost(Scope.ORGANIZATION, Visibility.MEMBERS_ONLY, PostStatus.ARCHIVED), viewer);
        }

        @Test
        @DisplayName("AC-1: 本文だけ・題名だけの自動保存も 409 CMS_030（どの分岐でも書き換えない）")
        void ac1_本文だけ題名だけも409() throws Exception {
            BlogPostEntity post = newPost(Scope.TEAM, Visibility.PUBLIC, PostStatus.PUBLISHED);
            String before = snapshot(post.getId());
            Map<String, Object> bodyOnly = new LinkedHashMap<>();
            bodyOnly.put("body", NEW_BODY);
            bodyOnly.put("version", post.getVersion());
            Map<String, Object> titleOnly = new LinkedHashMap<>();
            titleOnly.put("title", NEW_TITLE);
            titleOnly.put("version", post.getVersion());

            assertThat(outcome(autoSave(post.getId(), bodyOnly, teamAdminId))).isEqualTo(new Outcome(409, "CMS_030"));
            assertThat(outcome(autoSave(post.getId(), titleOnly, teamAdminId))).isEqualTo(new Outcome(409, "CMS_030"));
            assertThat(snapshot(post.getId())).isEqualTo(before);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-4: 公開側に出ない状態は従来どおり 200
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("公開側に出ない状態は従来どおり（AC-4）")
    class AllowedStatuses {

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = PostStatus.class, names = {"DRAFT", "PENDING_REVIEW", "PENDING_SELF_REVIEW", "REJECTED"})
        @DisplayName("AC-4: 公開側に出ない状態の自動保存は 200 で反映され、version が +1、版は作られない")
        void ac4_下書き系は200(PostStatus status) throws Exception {
            for (Scope scope : Scope.values()) {
                assertAccepted(newPost(scope, Visibility.MEMBERS_ONLY, status));
            }
        }

        @Test
        @DisplayName("AC-4: 予約中の DRAFT（未来の published_at）も 200 で反映される")
        void ac4_予約中の下書きは200() throws Exception {
            BlogPostEntity post = newPost(Scope.TEAM, Visibility.PUBLIC, PostStatus.DRAFT);
            em.createNativeQuery("UPDATE blog_posts SET published_at = :at WHERE id = :id")
                    .setParameter("at", LocalDateTime.of(2099, 1, 1, 9, 0))
                    .setParameter("id", post.getId()).executeUpdate();
            em.refresh(post);
            assertAccepted(post);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-6・AC-7: 門と照合の順序
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("判定の順序: 書込の門 → version 照合 → 状態（AC-6・AC-7）")
    class Order {

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = Scope.class, names = {"TEAM", "ORGANIZATION"})
        @DisplayName("AC-6: 閲覧できない部外者（他テナント一般・他スコープ ADMIN）には不存在 ID と同一の 404 CMS_001")
        void ac6_閲覧不可は不存在と同一の404(Scope scope) throws Exception {
            BlogPostEntity post = newPost(scope, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED);
            assertHiddenAsMissing(post, foreignId);
            assertHiddenAsMissing(post, foreignAdminId);
        }

        @Test
        @DisplayName("AC-6: ARCHIVED の記事でも門が先。部外者にも、書き込めない同スコープ一般メンバーにも不存在 ID と同一の 404 CMS_001（CMS_030 を返さない）")
        void ac6_アーカイブ済みも門が先() throws Exception {
            // 書込の門の閲覧判定（F00 の canView）は ARCHIVED を作者・管理者以外に見せないので、一般メンバーも 404 になる
            BlogPostEntity post = newPost(Scope.TEAM, Visibility.MEMBERS_ONLY, PostStatus.ARCHIVED);
            assertHiddenAsMissing(post, foreignId);
            assertHiddenAsMissing(post, memberId);
        }

        @Test
        @DisplayName("AC-6: 他人の個人ブログの公開記事（PRIVATE）には不存在 ID と同一の 404 CMS_001")
        void ac6_他人の個人記事は404() throws Exception {
            assertHiddenAsMissing(newPost(Scope.PERSONAL, Visibility.PRIVATE, PostStatus.PUBLISHED), foreignId);
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = Scope.class, names = {"TEAM", "ORGANIZATION"})
        @DisplayName("AC-6: PRIVATE を閲覧できない同スコープ一般メンバーにも同一の 404 CMS_001")
        void ac6_非公開は同一の404(Scope scope) throws Exception {
            assertHiddenAsMissing(newPost(scope, Visibility.PRIVATE, PostStatus.PUBLISHED), memberId);
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = Scope.class, names = {"TEAM", "ORGANIZATION"})
        @DisplayName("AC-6: 閲覧できるが書き込めない同スコープ一般メンバー（作者本人の MEMBER を含む。CMP-261207-0832）には 403 COMMON_002（CMS_030 を返さない）")
        void ac6_閲覧可で書込不可は403(Scope scope) throws Exception {
            BlogPostEntity post = newPost(scope, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED);
            String before = snapshot(post.getId());

            for (Long viewer : List.of(memberId, authorId)) {
                Outcome actual = outcome(autoSave(post.getId(), autoBody(post.getVersion()), viewer));
                assertThat(actual).as("viewer=" + viewer).isEqualTo(new Outcome(403, "COMMON_002"));
            }
            assertThat(snapshot(post.getId())).isEqualTo(before);
        }

        @Test
        @DisplayName("AC-6: 未ログインは 401")
        void ac6_未ログインは401() throws Exception {
            BlogPostEntity post = newPost(Scope.TEAM, Visibility.PUBLIC, PostStatus.PUBLISHED);
            String before = snapshot(post.getId());

            MvcResult result = mockMvc.perform(json(patch(POSTS + "/{id}/auto-save", post.getId()),
                    autoBody(post.getVersion()))).andReturn();

            assertThat(result.getResponse().getStatus()).isEqualTo(401);
            assertThat(snapshot(post.getId())).isEqualTo(before);
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(Scope.class)
        @DisplayName("AC-7: PUBLISHED の記事に version 不一致の自動保存 → 409 CMS_009（CMS_030 ではない）")
        void ac7_不一致はCMS_009(Scope scope) throws Exception {
            BlogPostEntity post = newPost(scope, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED);
            String before = snapshot(post.getId());

            Outcome actual = outcome(autoSave(post.getId(), autoBody(post.getVersion() - 1), writerOf(post)));

            assertThat(actual).isEqualTo(new Outcome(409, "CMS_009"));
            assertThat(snapshot(post.getId())).isEqualTo(before);
        }

        @Test
        @DisplayName("AC-7: PUBLISHED の記事に version が欠けた自動保存 → 400")
        void ac7_欠落は400() throws Exception {
            BlogPostEntity post = newPost(Scope.TEAM, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED);
            String before = snapshot(post.getId());
            Map<String, Object> body = autoBody(1);
            body.remove("version");

            assertThat(autoSave(post.getId(), body, teamAdminId).getResponse().getStatus()).isEqualTo(400);
            assertThat(snapshot(post.getId())).isEqualTo(before);
        }

        @Test
        @DisplayName("AC-8: 編集中にほかの人（チーム ADMIN）が公開した後の、編集者（MANAGE_CONTENT の DEPUTY_ADMIN）の自動保存は 409 CMS_009 で、公開中の内容は変わらない")
        void ac8_他者の公開後はCMS_009() throws Exception {
            BlogPostEntity post = newPost(Scope.TEAM, Visibility.PUBLIC, PostStatus.DRAFT);
            int editorVersion = post.getVersion();
            MvcResult published = mockMvc.perform(json(patch(POSTS + "/{id}/publish", post.getId()),
                    Map.of("status", "PUBLISHED")).with(user(teamAdminId.toString()))).andReturn();
            assertThat(published.getResponse().getStatus()).isEqualTo(200);
            String before = snapshot(post.getId());

            // CMP-261207-0832: 作者（MEMBER）はチーム記事に書けないので、編集者は書き込める別のスコープ管理者にする
            Outcome actual = outcome(autoSave(post.getId(), autoBody(editorVersion), teamDeputyId));

            assertThat(actual).isEqualTo(new Outcome(409, "CMS_009"));
            assertThat(snapshot(post.getId())).isEqualTo(before);
            assertThat(titleInDb(post.getId())).isEqualTo(post.getTitle());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-9: 台帳の流れ（自動保存 → 第三者の閲覧 → 保存 → 復元）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-9: 公開記事で 自動保存(409) → 部外者の閲覧は元の内容 → PUT で版に元の公開版 → 部外者は新しい題名 → 復元で公開のまま元の内容に戻り部外者にも即座に元の題名")
    void ac9_自動保存から復元までの流れ() throws Exception {
        // CMP-261207-0832: チーム記事を書けるのはスコープ管理者だけなので、編集者はチーム ADMIN
        BlogPostEntity post = newPost(Scope.TEAM, Visibility.PUBLIC, PostStatus.PUBLISHED);
        Long editor = teamAdminId;
        String originalTitle = post.getTitle();
        String originalBody = post.getBody();

        // 1. 編集者の自動保存は 409
        assertThat(outcome(autoSave(post.getId(), autoBody(post.getVersion()), editor)))
                .isEqualTo(new Outcome(409, "CMS_030"));

        // 2. 部外者の詳細・チーム一覧（他テナント）・公開ページの一覧（未ログイン）はどれも元の題名・本文
        String detail = outsiderDetail(post.getSlug());
        assertThat(detail).contains(originalTitle).contains(originalBody).doesNotContain(NEW_TITLE);
        assertThat(teamList(foreignId)).contains(originalTitle).doesNotContain(NEW_TITLE);
        assertThat(publicTeamList()).contains(originalTitle).doesNotContain(NEW_TITLE);

        // 3. 編集者の PUT は 200。版が 1 件増え、その版は元の公開版
        Map<String, Object> putBody = new LinkedHashMap<>();
        putBody.put("title", NEW_TITLE);
        putBody.put("body", NEW_BODY);
        putBody.put("version", versionInDb(post.getId()));
        MvcResult saved = mockMvc.perform(json(put(POSTS + "/{id}", post.getId()), putBody)
                .with(user(editor.toString()))).andReturn();
        assertThat(saved.getResponse().getStatus()).isEqualTo(200);
        assertThat(revisionCount(post.getId())).isEqualTo(1);
        Object[] revision = (Object[]) em.createNativeQuery(
                        "SELECT id, title, body FROM blog_post_revisions WHERE blog_post_id = :id")
                .setParameter("id", post.getId()).getSingleResult();
        assertThat(revision[1]).isEqualTo(originalTitle);
        assertThat(revision[2]).isEqualTo(originalBody);

        // 4. 部外者の詳細・公開ページの一覧は新しい題名
        assertThat(outsiderDetail(post.getSlug())).contains(NEW_TITLE).doesNotContain(originalTitle);
        assertThat(publicTeamList()).contains(NEW_TITLE).doesNotContain(originalTitle);

        // 5. 元の公開版から復元すると、公開のまま（状態を変えない。CMP-261206-2116）元の題名・本文に戻り、
        //    version が進み、部外者の詳細・公開ページの一覧にも即座に元の題名・本文が出る（再公開は要らない）
        int versionBeforeRestore = versionInDb(post.getId());
        MvcResult restored = mockMvc.perform(post(POSTS + "/{id}/revisions/{revisionId}/restore",
                post.getId(), ((Number) revision[0]).longValue()).with(user(editor.toString()))).andReturn();
        assertThat(restored.getResponse().getStatus()).isEqualTo(200);
        assertThat(titleInDb(post.getId())).isEqualTo(originalTitle);
        assertThat(String.valueOf(em.createNativeQuery("SELECT CONCAT(body, '|', status) FROM blog_posts WHERE id = :id")
                .setParameter("id", post.getId()).getSingleResult())).isEqualTo(originalBody + "|PUBLISHED");
        assertThat(versionInDb(post.getId())).isEqualTo(versionBeforeRestore + 1);
        assertThat(outsiderDetail(post.getSlug())).contains(originalTitle).contains(originalBody)
                .doesNotContain(NEW_TITLE);
        assertThat(publicTeamList()).contains(originalTitle).doesNotContain(NEW_TITLE);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 判定
    // ═════════════════════════════════════════════════════════════════════

    private void assertRejected(BlogPostEntity post, Long viewer) throws Exception {
        Long mediaId = newPendingMedia(post, viewer);
        String before = snapshot(post.getId());
        Map<String, Object> body = autoBody(post.getVersion());
        body.put("body", NEW_BODY + "\n\n![画像](" + mediaKey(post) + ")");

        Outcome actual = outcome(autoSave(post.getId(), body, viewer));

        assertThat(actual).as(post.getStatus() + " viewer=" + viewer).isEqualTo(new Outcome(409, "CMS_030"));
        assertThat(snapshot(post.getId())).as("記事・版不変").isEqualTo(before);
        assertThat(mediaPostId(mediaId)).as("本文メディアを記事に紐付けない").isNull();
    }

    private void assertAccepted(BlogPostEntity post) throws Exception {
        int current = versionInDb(post.getId());
        // 拒否側（assertRejected）と同じ本文メディアの fixture。許可される状態では記事に紐付くことで、拒否側の
        // 「紐付かない」が fixture の不備ではなく拒否の結果であることを裏付ける
        Long writer = writerOf(post);
        Long mediaId = newPendingMedia(post, writer);
        Map<String, Object> body = autoBody(current);
        body.put("body", NEW_BODY + "\n\n![画像](" + mediaKey(post) + ")");

        MvcResult result = autoSave(post.getId(), body, writer);

        assertThat(result.getResponse().getStatus()).as(post.getStatus().name()).isEqualTo(200);
        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
        assertThat(data.path("audit").path("version").asInt()).isEqualTo(current + 1);
        assertThat(titleInDb(post.getId())).isEqualTo(NEW_TITLE);
        assertThat(versionInDb(post.getId())).isEqualTo(current + 1);
        assertThat(revisionCount(post.getId())).isZero();
        assertThat(mediaPostId(mediaId)).as("本文メディアが記事に紐付く").isEqualTo(post.getId());
    }

    /**
     * 記事に書き込める人（CMP-261207-0832）。チーム・組織の記事はスコープ ADMIN（作者の MEMBER は書けない）、
     * 個人ブログの記事は作者本人。
     */
    private Long writerOf(BlogPostEntity post) {
        if (post.getTeamId() != null) {
            return teamAdminId;
        }
        if (post.getOrganizationId() != null) {
            return orgAdminId;
        }
        return authorId;
    }

    private void assertHiddenAsMissing(BlogPostEntity post, Long viewer) throws Exception {
        String before = snapshot(post.getId());
        Outcome missing = outcome(autoSave(MISSING_ID, autoBody(post.getVersion()), viewer));
        Outcome actual = outcome(autoSave(post.getId(), autoBody(post.getVersion()), viewer));

        assertThat(missing).isEqualTo(new Outcome(404, "CMS_001"));
        assertThat(actual).as("viewer=" + viewer).isEqualTo(missing);
        assertThat(objectMapper.readTree(actual.body()).path("error").path("message").asText())
                .isEqualTo(objectMapper.readTree(missing.body()).path("error").path("message").asText());
        assertThat(snapshot(post.getId())).isEqualTo(before);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 要求
    // ═════════════════════════════════════════════════════════════════════

    private Map<String, Object> autoBody(Integer version) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("title", NEW_TITLE);
        body.put("body", NEW_BODY);
        body.put("excerpt", "書きかけの要約");
        body.put("version", version);
        return body;
    }

    private MvcResult autoSave(long postId, Map<String, Object> body, Long viewer) throws Exception {
        return mockMvc.perform(json(patch(POSTS + "/{id}/auto-save", postId), body)
                .with(user(viewer.toString()))).andReturn();
    }

    private String outsiderDetail(String slug) throws Exception {
        MvcResult result = mockMvc.perform(get(POSTS + "/{slug}", slug).param("teamId", teamId.toString())
                .with(user(foreignId.toString()))).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        return result.getResponse().getContentAsString();
    }

    private String teamList(Long viewer) throws Exception {
        MvcResult result = mockMvc.perform(get(POSTS).param("teamId", teamId.toString())
                .with(user(viewer.toString()))).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        return result.getResponse().getContentAsString();
    }

    /** 公開ページ（F19.1）のチーム投稿一覧。未ログインで読む。 */
    private String publicTeamList() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/public/teams/{teamId}/posts", teamId)).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        return result.getResponse().getContentAsString();
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder builder, Map<String, ?> body)
            throws Exception {
        return builder.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
    }

    record Outcome(int status, String code, String body) {
        Outcome(int status, String code) {
            this(status, code, null);
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Outcome other && status == other.status
                    && java.util.Objects.equals(code, other.code);
        }

        @Override
        public int hashCode() {
            return java.util.Objects.hash(status, code);
        }

        @Override
        public String toString() {
            return status + " " + code;
        }
    }

    private Outcome outcome(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString();
        String code = null;
        if (!body.isBlank()) {
            JsonNode node = objectMapper.readTree(body).path("error").path("code");
            code = node.isMissingNode() || node.isNull() ? null : node.asText();
        }
        return new Outcome(result.getResponse().getStatus(), code, body);
    }

    // ═════════════════════════════════════════════════════════════════════
    // DB
    // ═════════════════════════════════════════════════════════════════════

    /** 記事の title・body・excerpt・reading_time・version・updated_at・リビジョン件数を1行にまとめた DB の写し。 */
    private String snapshot(Long postId) {
        em.flush();
        Object row = em.createNativeQuery(
                        "SELECT CONCAT_WS('|', p.title, p.body, IFNULL(p.excerpt, '-'), p.reading_time_minutes, "
                                + "p.version, p.updated_at, "
                                + "(SELECT COUNT(*) FROM blog_post_revisions r WHERE r.blog_post_id = p.id)) "
                                + "FROM blog_posts p WHERE p.id = :id")
                .setParameter("id", postId)
                .getSingleResult();
        return String.valueOf(row);
    }

    private int versionInDb(Long postId) {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT version FROM blog_posts WHERE id = :id")
                .setParameter("id", postId).getSingleResult()).intValue();
    }

    private String titleInDb(Long postId) {
        em.flush();
        return String.valueOf(em.createNativeQuery("SELECT title FROM blog_posts WHERE id = :id")
                .setParameter("id", postId).getSingleResult());
    }

    private long revisionCount(Long postId) {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM blog_post_revisions WHERE blog_post_id = :id")
                .setParameter("id", postId).getSingleResult()).longValue();
    }

    private Long mediaPostId(Long mediaId) {
        em.flush();
        Object value = em.createNativeQuery("SELECT blog_post_id FROM blog_media_uploads WHERE id = :id")
                .setParameter("id", mediaId).getSingleResult();
        return value == null ? null : ((Number) value).longValue();
    }

    private String mediaKey(BlogPostEntity post) {
        return "blog/" + scopeTypeOf(post) + "/" + scopeIdOf(post) + "/as-" + post.getSlug() + ".png";
    }

    private static String scopeTypeOf(BlogPostEntity post) {
        return post.getTeamId() != null ? "TEAM" : post.getOrganizationId() != null ? "ORGANIZATION" : "PERSONAL";
    }

    private static Long scopeIdOf(BlogPostEntity post) {
        return post.getTeamId() != null ? post.getTeamId()
                : post.getOrganizationId() != null ? post.getOrganizationId() : post.getUserId();
    }

    /** 編集者がアップロードし、まだ記事に紐付いていない本文メディア（自動保存が通れば記事に紐付く）。 */
    private Long newPendingMedia(BlogPostEntity post, Long uploaderId) {
        BlogMediaUploadEntity media = BlogMediaUploadEntity.builder()
                .uploaderId(uploaderId)
                .scopeType(scopeTypeOf(post))
                .scopeId(scopeIdOf(post))
                .s3Key(mediaKey(post))
                .fileSize(1024L)
                .contentType("image/png")
                .build();
        em.persist(media);
        em.flush();
        return media.getId();
    }

    private BlogPostEntity newPost(Scope scope, Visibility visibility, PostStatus status) {
        String slug = "as-" + UUID.randomUUID();
        BlogPostEntity post = BlogPostEntity.builder()
                .teamId(scope == Scope.TEAM ? teamId : null)
                .organizationId(scope == Scope.ORGANIZATION ? orgId : null)
                .userId(scope == Scope.PERSONAL ? authorId : null)
                .authorId(authorId)
                .title("公開版タイトル " + slug).slug(slug).body("公開版本文 " + slug)
                .excerpt("公開版要約 " + slug)
                .postType(PostType.BLOG).visibility(visibility).status(status)
                .readingTimeMinutes((short) 1)
                .build();
        em.persist(post);
        em.flush();
        return post;
    }

    private Long saveUser(String role) {
        UserEntity entity = UserEntity.builder().email("blog-as-" + role + "-" + key + "@example.com")
                .lastName("試練").firstName(role).displayName("自動保存 " + role).isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(entity);
        return entity.getId();
    }
}
