package com.mannschaft.app.cms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.entity.BlogPostTagEntity;
import com.mannschaft.app.cms.entity.BlogTagEntity;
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
import org.junit.jupiter.params.provider.ValueSource;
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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261202-1739 ブログ記事の PUT 更新・自動保存の楽観ロック（試練）。
 *
 * <p>request の {@code version} を必須にし（欠落・null は Bean Validation で 400）、保存済みの version と
 * 一致しなければ 409 {@code CMS_009} で何も書き換えない（ロストアップデート防止）。照合は書込の門の後に行う。
 * 実 Security フィルタ・実 MySQL を通す。並行競合（AC-8）は非トランザクションの
 * {@link BlogPostOptimisticLockConcurrencyIT} が受け持つ。</p>
 *
 * <p>version 0 以下（AC-5）は @Positive で 400 にはせず、一致しない値として 409 に固定する。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261202-1739 ブログ記事の楽観ロック（試練）")
class BlogPostOptimisticLockIT extends AbstractMySqlIntegrationTest {

    private static final String POSTS = "/api/v1/blog/posts";
    private static final String MY_POSTS = "/api/v1/users/me/blog/posts";
    private static final long MISSING_ID = 999_999_999L;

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
    private Long memberId;
    private Long foreignId;

    @Autowired private PlatformTransactionManager transactionManager;
    private Long otherTeamId;

    private void createCommittedScopes() {
        key = UUID.randomUUID().toString().substring(0, 8);
        var transaction = new TransactionTemplate(transactionManager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.executeWithoutResult(status -> {
            teamId = TeamOrgFixtureHelper.insertTeam(em, "楽観ロックのチーム", "blog-ol-team-" + key);
            orgId = TeamOrgFixtureHelper.insertOrganization(em, "楽観ロックの組織", "blog-ol-org-" + key);
            otherTeamId = TeamOrgFixtureHelper.insertTeam(em, "他テナントのチーム", "blog-ol-other-" + key);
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
        foreignId = saveUser("foreign");
        for (Long user : List.of(authorId, memberId)) {
            MembershipTestHelper.insertMembership(em, user, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, user, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertMembership(em, foreignId, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        // CMP-261207-0832: チーム・組織の記事を書けるのはスコープ管理者だけ。作者は両スコープの ADMIN とする
        MembershipTestHelper.insertUserRole(em, authorId, "ADMIN", teamId, null);
        MembershipTestHelper.insertUserRole(em, authorId, "ADMIN", null, orgId);
        em.flush();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-1〜AC-7・AC-11: PUT（team・org・個人の全経路）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("PUT の version 照合")
    class PutVersion {

        @ParameterizedTest(name = "{0}")
        @EnumSource(Scope.class)
        @DisplayName("AC-1/AC-11: 現在値 -1 の version の PUT は 409 CMS_009 で DB 不変")
        void ac1_古いversionは409(Scope scope) throws Exception {
            BlogPostEntity post = newPost(scope, PostStatus.DRAFT);
            bump(post);
            String before = snapshot(post.getId());

            Outcome actual = outcome(putPost(scope, post.getId(), putBody(post.getVersion() - 1), authorId));

            assertThat(actual).isEqualTo(new Outcome(409, "CMS_009"));
            assertThat(snapshot(post.getId())).isEqualTo(before);
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(Scope.class)
        @DisplayName("AC-2/AC-11: version 一致の PUT は 200、audit.version は +1、本文も更新される")
        void ac2_一致は200でversionが進む(Scope scope) throws Exception {
            BlogPostEntity post = newPost(scope, PostStatus.DRAFT);
            int current = post.getVersion();

            MvcResult result = putPost(scope, post.getId(), putBody(current), authorId);

            assertThat(result.getResponse().getStatus()).isEqualTo(200);
            JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
            assertThat(data.path("audit").path("version").asInt()).isEqualTo(current + 1);
            assertThat(data.path("content").path("body").asText()).isEqualTo("更新本文");
            assertThat(snapshot(post.getId())).contains("更新題|更新本文");
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(Scope.class)
        @DisplayName("AC-3: 現在値 +1 の version の PUT は 409 で DB 不変")
        void ac3_未来のversionは409(Scope scope) throws Exception {
            BlogPostEntity post = newPost(scope, PostStatus.DRAFT);
            String before = snapshot(post.getId());

            Outcome actual = outcome(putPost(scope, post.getId(), putBody(post.getVersion() + 1), authorId));

            assertThat(actual).isEqualTo(new Outcome(409, "CMS_009"));
            assertThat(snapshot(post.getId())).isEqualTo(before);
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(Scope.class)
        @DisplayName("AC-4: version が null の PUT は 400 で DB 不変")
        void ac4_nullは400(Scope scope) throws Exception {
            BlogPostEntity post = newPost(scope, PostStatus.DRAFT);
            String before = snapshot(post.getId());
            Map<String, Object> body = putBody(1);
            body.put("version", null);

            assertThat(putPost(scope, post.getId(), body, authorId).getResponse().getStatus()).isEqualTo(400);
            assertThat(snapshot(post.getId())).isEqualTo(before);
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(Scope.class)
        @DisplayName("AC-4: version キーが欠落した PUT は 400 で DB 不変")
        void ac4_欠落は400(Scope scope) throws Exception {
            BlogPostEntity post = newPost(scope, PostStatus.DRAFT);
            String before = snapshot(post.getId());
            Map<String, Object> body = putBody(1);
            body.remove("version");

            assertThat(putPost(scope, post.getId(), body, authorId).getResponse().getStatus()).isEqualTo(400);
            assertThat(snapshot(post.getId())).isEqualTo(before);
        }

        @ParameterizedTest(name = "version={0}")
        @ValueSource(ints = {0, -1, -100})
        @DisplayName("AC-5: version が 0 以下なら 409 CMS_009（400 にはしない）で DB 不変")
        void ac5_0以下は409(int version) throws Exception {
            BlogPostEntity post = newPost(Scope.TEAM, PostStatus.DRAFT);
            String before = snapshot(post.getId());

            Outcome actual = outcome(putPost(Scope.TEAM, post.getId(), putBody(version), authorId));

            assertThat(actual).isEqualTo(new Outcome(409, "CMS_009"));
            assertThat(snapshot(post.getId())).isEqualTo(before);
        }

        @Test
        @DisplayName("AC-6: PUBLISHED 記事に古い version で PUT してもリビジョンは増えない")
        void ac6_公開記事の古いversionはリビジョンを増やさない() throws Exception {
            BlogPostEntity post = newPost(Scope.TEAM, PostStatus.PUBLISHED);
            bump(post);
            assertThat(revisionCount(post.getId())).isZero();

            Outcome actual = outcome(putPost(Scope.TEAM, post.getId(), putBody(post.getVersion() - 1), authorId));

            assertThat(actual).isEqualTo(new Outcome(409, "CMS_009"));
            assertThat(revisionCount(post.getId())).isZero();
        }

        @Test
        @DisplayName("AC-6（回帰）: PUBLISHED 記事に一致する version で PUT するとリビジョンが1件増える")
        void ac6_公開記事の一致はリビジョンが増える() throws Exception {
            BlogPostEntity post = newPost(Scope.TEAM, PostStatus.PUBLISHED);

            assertThat(putPost(Scope.TEAM, post.getId(), putBody(post.getVersion()), authorId)
                    .getResponse().getStatus()).isEqualTo(200);
            assertThat(revisionCount(post.getId())).isEqualTo(1);
        }

        @Test
        @DisplayName("AC-7: タグ変更を伴う古い version の PUT でも blog_post_tags は変わらない")
        void ac7_古いversionはタグを変えない() throws Exception {
            BlogPostEntity post = newPost(Scope.TEAM, PostStatus.DRAFT);
            Long tagA = newTag("A");
            Long tagB = newTag("B");
            em.persist(new BlogPostTagEntity(post.getId(), tagA));
            em.flush();
            bump(post);
            String before = snapshot(post.getId());
            Map<String, Object> body = putBody(post.getVersion() - 1);
            body.put("tagIds", List.of(tagB));

            Outcome actual = outcome(putPost(Scope.TEAM, post.getId(), body, authorId));

            assertThat(actual).isEqualTo(new Outcome(409, "CMS_009"));
            assertThat(tagIds(post.getId())).containsExactly(tagA);
            assertThat(snapshot(post.getId())).isEqualTo(before);
        }

        @Test
        @DisplayName("AC-7（回帰）: 一致する version のタグ変更 PUT はタグを付け替える")
        void ac7_一致はタグを付け替える() throws Exception {
            BlogPostEntity post = newPost(Scope.TEAM, PostStatus.DRAFT);
            Long tagA = newTag("A");
            Long tagB = newTag("B");
            em.persist(new BlogPostTagEntity(post.getId(), tagA));
            em.flush();
            Map<String, Object> body = putBody(post.getVersion());
            body.put("tagIds", List.of(tagB));

            assertThat(putPost(Scope.TEAM, post.getId(), body, authorId).getResponse().getStatus()).isEqualTo(200);
            assertThat(tagIds(post.getId())).containsExactly(tagB);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-9: 自動保存
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("自動保存の version 照合（AC-9）")
    class AutoSaveVersion {

        @Test
        @DisplayName("AC-9: 古い version の自動保存は 409 CMS_009 で DB 不変")
        void ac9_古いversionは409() throws Exception {
            BlogPostEntity post = newPost(Scope.TEAM, PostStatus.DRAFT);
            bump(post);
            String before = snapshot(post.getId());

            Outcome actual = outcome(autoSave(post.getId(), autoBody(post.getVersion() - 1), authorId));

            assertThat(actual).isEqualTo(new Outcome(409, "CMS_009"));
            assertThat(snapshot(post.getId())).isEqualTo(before);
        }

        @Test
        @DisplayName("AC-9: 現在値 +1 の version の自動保存は 409 で DB 不変")
        void ac9_未来のversionは409() throws Exception {
            BlogPostEntity post = newPost(Scope.TEAM, PostStatus.DRAFT);
            String before = snapshot(post.getId());

            Outcome actual = outcome(autoSave(post.getId(), autoBody(post.getVersion() + 1), authorId));

            assertThat(actual).isEqualTo(new Outcome(409, "CMS_009"));
            assertThat(snapshot(post.getId())).isEqualTo(before);
        }

        @Test
        @DisplayName("AC-9: version が null または欠落した自動保存は 400 で DB 不変")
        void ac9_nullと欠落は400() throws Exception {
            BlogPostEntity post = newPost(Scope.TEAM, PostStatus.DRAFT);
            String before = snapshot(post.getId());
            Map<String, Object> nullBody = autoBody(1);
            nullBody.put("version", null);
            Map<String, Object> missingBody = autoBody(1);
            missingBody.remove("version");

            assertThat(autoSave(post.getId(), nullBody, authorId).getResponse().getStatus()).isEqualTo(400);
            assertThat(autoSave(post.getId(), missingBody, authorId).getResponse().getStatus()).isEqualTo(400);
            assertThat(snapshot(post.getId())).isEqualTo(before);
        }

        @Test
        @DisplayName("AC-9: version 一致の自動保存は 200 で、本文が更新され audit.version が +1 になる")
        void ac9_一致は200() throws Exception {
            BlogPostEntity post = newPost(Scope.TEAM, PostStatus.DRAFT);
            int current = post.getVersion();

            MvcResult result = autoSave(post.getId(), autoBody(current), authorId);

            assertThat(result.getResponse().getStatus()).isEqualTo(200);
            JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
            assertThat(data.path("audit").path("version").asInt()).isEqualTo(current + 1);
            assertThat(snapshot(post.getId())).contains("自動保存本文");
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-10: 認可が先
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("認可が version 照合より先（AC-10）")
    class AuthorizationFirst {

        @ParameterizedTest(name = "{0}")
        @EnumSource(Scope.class)
        @DisplayName("AC-10: 閲覧不可の他人が不一致 version で PUT しても、不存在 ID と同一の 404 CMS_001")
        void ac10_閲覧不可は404(Scope scope) throws Exception {
            BlogPostEntity post = newPost(scope, PostStatus.DRAFT);
            String before = snapshot(post.getId());
            Long viewer = scope == Scope.PERSONAL ? foreignId : memberId;

            Outcome missing = outcome(putPost(scope, MISSING_ID, putBody(post.getVersion() - 1), viewer));
            Outcome actual = outcome(putPost(scope, post.getId(), putBody(post.getVersion() - 1), viewer));

            assertThat(missing).isEqualTo(new Outcome(404, "CMS_001"));
            assertThat(actual).isEqualTo(missing);
            assertThat(objectMapper.readTree(actual.body()).path("error").path("message").asText())
                    .isEqualTo(objectMapper.readTree(missing.body()).path("error").path("message").asText());
            assertThat(snapshot(post.getId())).isEqualTo(before);
        }

        @Test
        @DisplayName("AC-10: 閲覧不可の他人の自動保存も、不一致 version で不存在 ID と同一の 404")
        void ac10_自動保存も404() throws Exception {
            BlogPostEntity post = newPost(Scope.TEAM, PostStatus.DRAFT);
            String before = snapshot(post.getId());

            Outcome missing = outcome(autoSave(MISSING_ID, autoBody(post.getVersion() - 1), memberId));
            Outcome actual = outcome(autoSave(post.getId(), autoBody(post.getVersion() - 1), memberId));

            assertThat(missing).isEqualTo(new Outcome(404, "CMS_001"));
            assertThat(actual).isEqualTo(missing);
            assertThat(snapshot(post.getId())).isEqualTo(before);
        }

        @Test
        @DisplayName("AC-10: 閲覧可・書込不可の者が不一致 version で PUT しても 403 COMMON_002（409 にしない）")
        void ac10_閲覧可で書込不可は403() throws Exception {
            BlogPostEntity post = newPost(Scope.TEAM, PostStatus.PUBLISHED);
            String before = snapshot(post.getId());

            Outcome actual = outcome(putPost(Scope.TEAM, post.getId(), putBody(post.getVersion() - 1), memberId));

            assertThat(actual).isEqualTo(new Outcome(403, "COMMON_002"));
            assertThat(snapshot(post.getId())).isEqualTo(before);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 検分指摘: PATCH 系の応答の version と、タグだけの PUT の version 加算
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("PATCH 系の応答の audit.version と PUT の version 加算")
    class VersionAdvance {

        @Test
        @DisplayName("検分1: 公開ステータス変更（changeStatus）の応答の audit.version は加算後（元の値 +1）")
        void changeStatusの応答は加算後のversion() throws Exception {
            BlogPostEntity post = newPost(Scope.TEAM, PostStatus.DRAFT);
            int current = post.getVersion();

            MvcResult result = mockMvc.perform(json(patch(POSTS + "/{id}/publish", post.getId()),
                    Map.of("status", "PUBLISHED")).with(user(authorId.toString()))).andReturn();

            assertThat(result.getResponse().getStatus()).isEqualTo(200);
            assertThat(objectMapper.readTree(result.getResponse().getContentAsString())
                    .path("data").path("audit").path("version").asInt()).isEqualTo(current + 1);
            assertThat(versionInDb(post.getId())).isEqualTo(current + 1);
        }

        @Test
        @DisplayName("検分1: セルフレビュー（selfReview）の応答の audit.version は加算後（元の値 +1）")
        void selfReviewの応答は加算後のversion() throws Exception {
            BlogPostEntity post = newPost(Scope.PERSONAL, PostStatus.PENDING_SELF_REVIEW);
            int current = post.getVersion();

            MvcResult result = mockMvc.perform(json(patch(MY_POSTS + "/{id}/self-review", post.getId()),
                    Map.of("action", "DRAFT")).with(user(authorId.toString()))).andReturn();

            assertThat(result.getResponse().getStatus()).isEqualTo(200);
            assertThat(objectMapper.readTree(result.getResponse().getContentAsString())
                    .path("data").path("audit").path("version").asInt()).isEqualTo(current + 1);
        }

        @Test
        @DisplayName("検分1: public-visible の応答は 200 で、加算後の version を返す")
        void publicVisibleの応答は加算後のversion() throws Exception {
            BlogPostEntity post = newPost(Scope.TEAM, PostStatus.PUBLISHED);
            int current = post.getVersion();

            MvcResult result = mockMvc.perform(json(patch(POSTS + "/{id}/public-visible", post.getId()),
                    Map.of("publicVisible", false)).with(user(authorId.toString()))).andReturn();

            assertThat(result.getResponse().getStatus()).isEqualTo(200);
            JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
            assertThat(data.path("version").asInt()).isEqualTo(current + 1);
            assertThat(data.path("publicVisible").asBoolean()).isFalse();
            assertThat(versionInDb(post.getId())).isEqualTo(current + 1);
        }

        @Test
        @DisplayName("検分4: タグだけを変える PUT でも version は +1 される")
        void タグだけのPUTでもversionが進む() throws Exception {
            BlogPostEntity post = newPost(Scope.TEAM, PostStatus.DRAFT);
            Long tagA = newTag("A");
            Long tagB = newTag("B");
            em.persist(new BlogPostTagEntity(post.getId(), tagA));
            em.flush();
            int current = post.getVersion();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("title", post.getTitle());
            body.put("body", post.getBody());
            body.put("version", current);
            body.put("tagIds", List.of(tagB));

            MvcResult result = putPost(Scope.TEAM, post.getId(), body, authorId);

            assertThat(result.getResponse().getStatus()).isEqualTo(200);
            assertThat(objectMapper.readTree(result.getResponse().getContentAsString())
                    .path("data").path("audit").path("version").asInt()).isEqualTo(current + 1);
            assertThat(versionInDb(post.getId())).isEqualTo(current + 1);
            assertThat(tagIds(post.getId())).containsExactly(tagB);
        }

        @Test
        @DisplayName("検分4: 内容が同じ PUT でも version は +1 される（1回の PUT で +1 のみ）")
        void 同一内容のPUTでもversionが進む() throws Exception {
            BlogPostEntity post = newPost(Scope.TEAM, PostStatus.DRAFT);
            int current = post.getVersion();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("title", post.getTitle());
            body.put("body", post.getBody());
            body.put("version", current);

            MvcResult result = putPost(Scope.TEAM, post.getId(), body, authorId);

            assertThat(result.getResponse().getStatus()).isEqualTo(200);
            assertThat(versionInDb(post.getId())).isEqualTo(current + 1);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private Map<String, Object> putBody(Integer version) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("title", "更新題");
        body.put("body", "更新本文");
        body.put("version", version);
        return body;
    }

    private Map<String, Object> autoBody(Integer version) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("body", "自動保存本文");
        body.put("version", version);
        return body;
    }

    private MvcResult putPost(Scope scope, long postId, Map<String, Object> body, Long viewer) throws Exception {
        String base = scope == Scope.PERSONAL ? MY_POSTS : POSTS;
        return mockMvc.perform(json(put(base + "/{id}", postId), body).with(user(viewer.toString()))).andReturn();
    }

    private MvcResult autoSave(long postId, Map<String, Object> body, Long viewer) throws Exception {
        return mockMvc.perform(json(patch(POSTS + "/{id}/auto-save", postId), body)
                .with(user(viewer.toString()))).andReturn();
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

    /** 記事の title・body・version・リビジョン件数・タグを1行にまとめた DB の写し。書込が起きていないことの判定に使う。 */
    private String snapshot(Long postId) {
        em.flush();
        Object row = em.createNativeQuery(
                        "SELECT CONCAT_WS('|', p.title, p.body, p.version, "
                                + "(SELECT COUNT(*) FROM blog_post_revisions r WHERE r.blog_post_id = p.id), "
                                + "IFNULL((SELECT GROUP_CONCAT(t.blog_tag_id ORDER BY t.blog_tag_id) "
                                + "FROM blog_post_tags t WHERE t.blog_post_id = p.id), '-')) "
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

    private long revisionCount(Long postId) {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM blog_post_revisions WHERE blog_post_id = :id")
                .setParameter("id", postId).getSingleResult()).longValue();
    }

    @SuppressWarnings("unchecked")
    private List<Long> tagIds(Long postId) {
        em.flush();
        return ((List<Number>) em.createNativeQuery(
                        "SELECT blog_tag_id FROM blog_post_tags WHERE blog_post_id = :id ORDER BY blog_tag_id")
                .setParameter("id", postId).getResultList()).stream().map(Number::longValue).toList();
    }

    /** 別の更新で version が進んだ状態を作る（DB 上の version を +1 し、永続化コンテキストへ反映する）。 */
    private void bump(BlogPostEntity post) {
        em.flush();
        em.createNativeQuery("UPDATE blog_posts SET version = version + 1 WHERE id = :id")
                .setParameter("id", post.getId()).executeUpdate();
        em.refresh(post);
    }

    private Long newTag(String name) {
        BlogTagEntity tag = BlogTagEntity.builder().teamId(teamId).name(name + key).build();
        em.persist(tag);
        em.flush();
        return tag.getId();
    }

    private BlogPostEntity newPost(Scope scope, PostStatus status) {
        String slug = "ol-" + UUID.randomUUID();
        BlogPostEntity post = BlogPostEntity.builder()
                .teamId(scope == Scope.TEAM ? teamId : null)
                .organizationId(scope == Scope.ORGANIZATION ? orgId : null)
                .userId(scope == Scope.PERSONAL ? authorId : null)
                .authorId(authorId)
                .title("元題 " + slug).slug(slug).body("元本文 " + slug)
                .postType(PostType.BLOG).visibility(Visibility.MEMBERS_ONLY).status(status)
                .readingTimeMinutes((short) 1)
                .build();
        em.persist(post);
        em.flush();
        return post;
    }

    private Long saveUser(String role) {
        UserEntity entity = UserEntity.builder().email("blog-ol-" + role + "-" + key + "@example.com")
                .lastName("試練").firstName(role).displayName("楽観ロック " + role).isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(entity);
        return entity.getId();
    }
}
