package com.mannschaft.app.cms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.visibility.BlogPostVisibilityResolver;
import com.mannschaft.app.common.visibility.AbstractContentVisibilityResolver;
import com.mannschaft.app.common.visibility.FollowBatchService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.social.FollowerType;
import com.mannschaft.app.social.entity.FollowEntity;
import com.mannschaft.app.social.entity.UserSocialProfileEntity;
import com.mannschaft.app.social.visibility.FollowReadabilityQueryImpl;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.BoundSqlCapture;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.user.entity.UserBlockEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261008-1704 試練（PR-A / BE）: 個人ブログの FOLLOWERS_ONLY 記事の閲覧契約。
 *
 * <p>正本は軍議案（改訂5・最終）§3 の AC と末尾の「殿の補正」「マスター御裁可（最終）」。実 Security フィルタ・実 F00 Resolver・
 * 実 MySQL を通し、DB・認可・自前 Bean はモックしない。人物: A（実名の作者）、F（A のフォロワー）、N（非フォロワー）、
 * T（他チームの ADMIN）、S（SYSTEM_ADMIN）。記事 P は A の個人ブログの PUBLISHED × FOLLOWERS_ONLY。</p>
 *
 * <p>経路: 個人ブログ一覧 {@code /api/v1/users/{A}/blog/posts}、詳細 {@code /api/v1/users/{A}/blog/posts/{slug}}、
 * 汎用 slug {@code /api/v1/blog/posts/{slug}?userId={A}}、マイ記事 {@code /api/v1/users/me/blog/posts[/{id}]}、
 * リアクション {@code /api/v1/blog/posts/{id}/reactions}、書込の門 {@code /api/v1/blog/posts/{id}[/publish|/duplicate]}。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261008-1704 個人ブログ FOLLOWERS_ONLY 閲覧契約（試練）")
class PersonalBlogFollowersOnlyIT extends AbstractMySqlIntegrationTest {

    private static final String USER_LIST = "/api/v1/users/{userId}/blog/posts";
    private static final String USER_DETAIL = "/api/v1/users/{userId}/blog/posts/{slug}";
    private static final String GENERIC_DETAIL = "/api/v1/blog/posts/{slug}";
    private static final String MY_LIST = "/api/v1/users/me/blog/posts";
    private static final String MY_DETAIL = "/api/v1/users/me/blog/posts/{id}";
    private static final String REACTIONS = "/api/v1/blog/posts/{postId}/reactions";

    /**
     * AC-12: 変更前の公開詳細（data）のキー経路。実測で採取し、変更前（86a2f30f）の BlogPostResponse と照合して固定した
     * （差分は作者向けの identity の追加だけで、NON_NULL のため公開応答には出ない）。
     */
    private static final List<String> PUBLIC_DETAIL_SNAPSHOT = List.of(
            "accessState", "audit", "audit.createdAt", "audit.publishedAt", "audit.updatedAt", "audit.version",
            "content", "content.body", "content.coverImageUrl", "content.excerpt", "content.slug", "content.title",
            "id", "meta", "meta.allowComments", "meta.pinned", "meta.postType", "meta.priority",
            "meta.publicVisible", "meta.status", "meta.visibility", "scope", "scope.authorId",
            "scope.organizationId", "scope.organizationSlug", "scope.teamId", "scope.teamSlug", "scope.userId",
            "series", "series.seriesId", "series.seriesOrder", "stats", "stats.mitayo", "stats.mitayoCount",
            "stats.readingTimeMinutes", "stats.viewCount", "tags");
    /** AC-12: 変更前の公開一覧の要素のキー経路（実測で詳細と同じ）。 */
    private static final List<String> PUBLIC_LIST_ITEM_SNAPSHOT = PUBLIC_DETAIL_SNAPSHOT;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private BlogPostVisibilityResolver blogPostVisibilityResolver;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @PersistenceContext
    private EntityManager em;

    private String key;
    private Long a;
    private Long f;
    private Long n;
    private Long t;
    private Long s;
    private BlogPostEntity p;
    private Long writableTeam;
    private Long writableOrganization;

    @BeforeEach
    void setUp(TestInfo testInfo) {
        key = UUID.randomUUID().toString().substring(0, 8);
        Class<?> testClass = testInfo.getTestClass().orElseThrow();
        if (testClass == ScopedWrites.class || testClass == PersonalOnlyAndAnonymous.class) {
            var parentTransaction = new TransactionTemplate(transactionManager);
            parentTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            parentTransaction.executeWithoutResult(status -> {
                writableTeam = TeamOrgFixtureHelper.insertTeam(em, "AC11 チーム", "fo-ac11-team-" + key);
                if (testClass == ScopedWrites.class) {
                    writableOrganization = TeamOrgFixtureHelper.insertOrganization(em, "AC11 組織", "fo-ac11-org-" + key);
                }
            });
        }
        a = saveUser("author");
        f = saveUser("follower");
        n = saveUser("stranger");
        t = saveUser("other-team-admin");
        s = saveUser("sysadmin");
        Long otherTeam = TeamOrgFixtureHelper.insertTeam(em, "他チーム", "fo-other-team-" + key);
        MembershipTestHelper.insertMembership(em, t, ScopeType.TEAM, otherTeam, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, t, "ADMIN", otherTeam, null);
        MembershipTestHelper.insertUserRole(em, s, "SYSTEM_ADMIN", null, null);
        p = personalPost(a, Visibility.FOLLOWERS_ONLY, PostStatus.PUBLISHED);
        follow(f, a);
        em.flush();
    }

    @AfterEach
    void deleteCommittedParents() {
        if (writableTeam == null && writableOrganization == null) {
            return;
        }
        if (TestTransaction.isActive()) {
            TestTransaction.flagForRollback();
            TestTransaction.end();
        }
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            deleteCommittedParent("TEAM", "teams", writableTeam, "fo-ac11-team-" + key);
            deleteCommittedParent("ORGANIZATION", "organizations", writableOrganization, "fo-ac11-org-" + key);
        });
    }

    private void deleteCommittedParent(String kind, String table, Long id, String slug) {
        if (id != null) {
            ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, kind, id);
            em.createNativeQuery("DELETE FROM " + table + " WHERE id = :id AND slug = :slug")
                    .setParameter("id", id).setParameter("slug", slug).executeUpdate();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // A. 閲覧権限（AC-1〜AC-8）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("A. 閲覧権限")
    class Readability {

        @Test
        @DisplayName("AC-1: F の個人ブログ一覧に P が出て、meta.total / meta.totalPages にも数えられる")
        void ac1_フォロワーの一覧に出る() throws Exception {
            String pub = personalPost(a, Visibility.PUBLIC, PostStatus.PUBLISHED).getSlug();
            em.flush();

            JsonNode body = okList(f, a, 0, 1);

            assertThat(body.path("meta").path("total").asLong()).isEqualTo(2);
            assertThat(body.path("meta").path("totalPages").asLong()).isEqualTo(2);
            JsonNode all = okList(f, a, 0, 20);
            assertThat(slugs(all)).containsExactlyInAnyOrder(p.getSlug(), pub);
        }

        @Test
        @DisplayName("AC-2: F は P の詳細を 200 で取得でき、汎用 slug ?userId={A} からも 200")
        void ac2_フォロワーは詳細を取得できる() throws Exception {
            assertThat(status(userDetail(f, a, p.getSlug()))).isEqualTo(200);
            assertThat(status(genericDetail(f, p.getSlug(), a.toString()))).isEqualTo(200);
        }

        @Test
        @DisplayName("AC-3: A は P の詳細を 200 で取得でき、マイブログ一覧・個人ブログ一覧にも P が出る")
        void ac3_作者本人は見える() throws Exception {
            assertThat(status(userDetail(a, a, p.getSlug()))).isEqualTo(200);
            assertThat(status(myDetail(a, p.getId()))).isEqualTo(200);
            JsonNode mine = okJson(get(MY_LIST).with(user(a.toString())));
            assertThat(slugs(mine)).contains(p.getSlug());
            assertThat(slugs(okList(a, a, 0, 20))).contains(p.getSlug());
        }

        @Test
        @DisplayName("AC-4: N の一覧に P は出ず件数にも入らない。詳細は 404 CMS_001 で、存在しない slug と区別できない")
        void ac4_非フォロワーには見えない() throws Exception {
            String pub = personalPost(a, Visibility.PUBLIC, PostStatus.PUBLISHED).getSlug();
            em.flush();

            JsonNode body = okList(n, a, 0, 20);
            assertThat(body.path("meta").path("total").asLong()).isEqualTo(1);
            assertThat(slugs(body)).containsExactly(pub);

            Outcome missing = outcome(userDetail(n, a, "no-such-slug-" + key));
            assertThat(missing.status()).isEqualTo(404);
            assertThat(missing.code()).isEqualTo("CMS_001");
            assertThat(outcome(userDetail(n, a, p.getSlug()))).isEqualTo(missing.withBody(null));
            assertThat(outcome(genericDetail(n, p.getSlug(), a.toString())).withBody(null))
                    .isEqualTo(outcome(genericDetail(n, "no-such-slug-" + key, a.toString())).withBody(null));
        }

        @Test
        @DisplayName("AC-5: 未ログインには一覧・詳細とも見えない（現行どおり）")
        void ac5_未ログインには見えない() throws Exception {
            // 現行: 個人ブログ API は認証必須で、未ログインは一覧・詳細とも 401（本文に P は出ない）
            MvcResult list = mockMvc.perform(get(USER_LIST, a)).andReturn();
            assertThat(list.getResponse().getStatus()).isEqualTo(401);
            assertThat(list.getResponse().getContentAsString()).doesNotContain(p.getSlug());
            MvcResult detail = mockMvc.perform(get(USER_DETAIL, a, p.getSlug())).andReturn();
            assertThat(detail.getResponse().getStatus()).isEqualTo(401);
            assertThat(detail.getResponse().getContentAsString()).doesNotContain(p.getSlug());
        }

        @Test
        @DisplayName("AC-6: 他チームの ADMIN と SYSTEM_ADMIN は、フォローしていなければ P を見られない")
        void ac6_管理者でもフォローしていなければ見えない() throws Exception {
            assertThat(slugs(okList(t, a, 0, 20))).doesNotContain(p.getSlug());
            assertThat(status(userDetail(t, a, p.getSlug()))).isEqualTo(404);
            MvcResult bySys = mockMvc.perform(get(USER_DETAIL, a, p.getSlug())
                    .with(user(s.toString()).roles("SYSTEM_ADMIN"))).andReturn();
            assertThat(bySys.getResponse().getStatus()).isEqualTo(404);
        }

        @Test
        @DisplayName("AC-7: 逆向きのフォロー（A→N）、チームから A へのフォロー、数値 ID が同じ TEAM の follows 行では開かない")
        void ac7_別種のフォローでは開かない() throws Exception {
            follow(a, n); // 逆向き
            em.persist(FollowEntity.builder().followerType(FollowerType.TEAM).followerId(n)
                    .followedType(FollowerType.USER).followedId(a).build()); // N と同じ数値 ID のチームから A へ
            em.persist(FollowEntity.builder().followerType(FollowerType.USER).followerId(n)
                    .followedType(FollowerType.TEAM).followedId(a).build()); // N から A と同じ数値 ID のチームへ
            em.flush();

            assertThat(slugs(okList(n, a, 0, 20))).doesNotContain(p.getSlug());
            assertThat(status(userDetail(n, a, p.getSlug()))).isEqualTo(404);
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = PostStatus.class, names = {
                "DRAFT", "PENDING_REVIEW", "PENDING_SELF_REVIEW", "REJECTED", "UNPUBLISHED"})
        @DisplayName("AC-8: P が DRAFT 群のとき、F には見えず、作者のマイ記事では取得できる")
        void ac8_下書き群は作者のみ(PostStatus status) throws Exception {
            BlogPostEntity draft = personalPost(a, Visibility.FOLLOWERS_ONLY, status);
            em.flush();

            assertThat(slugs(okList(f, a, 0, 20))).doesNotContain(draft.getSlug()).contains(p.getSlug());
            assertThat(status(userDetail(f, a, draft.getSlug()))).isEqualTo(404);
            assertThat(status(myDetail(a, draft.getId()))).isEqualTo(200);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // B. 個人限定と匿名（AC-10〜AC-12 / AC-43）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("B. 個人限定と匿名名義")
    class PersonalOnlyAndAnonymous {

        @Test
        @DisplayName("AC-10: 匿名名義の FOLLOWERS_ONLY（A'）は F にも N にも見えない（一覧・件数・詳細・汎用 slug・リアクション）。A だけが見える")
        void ac10_匿名名義は作者のみ() throws Exception {
            Long profile = socialProfile(a);
            BlogPostEntity anon = anonymousPost(a, profile, Visibility.FOLLOWERS_ONLY);
            em.flush();

            for (Long viewer : List.of(f, n)) {
                JsonNode list = okList(viewer, a, 0, 20);
                assertThat(slugs(list)).as("viewer " + viewer).doesNotContain(anon.getSlug());
                assertThat(status(userDetail(viewer, a, anon.getSlug()))).as("viewer " + viewer).isEqualTo(404);
                assertThat(status(genericDetail(viewer, anon.getSlug(), a.toString()))).isEqualTo(404);
                assertThat(status(reaction(viewer, anon.getId()))).as("reaction " + viewer).isEqualTo(404);
            }
            assertThat(okList(f, a, 0, 20).path("meta").path("total").asLong())
                    .as("F の件数は P の 1 件だけ").isEqualTo(1);
            assertThat(status(myDetail(a, anon.getId()))).isEqualTo(200);
        }

        @Test
        @DisplayName("AC-11: 個人・実名の記事は FOLLOWERS_ONLY で作成できる（前提の対照）")
        void ac11_個人実名は作成できる() throws Exception {
            MvcResult created = mockMvc.perform(post(MY_LIST).with(user(a.toString()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("title", "フォロワー限定", "body", "本文", "visibility", "FOLLOWERS_ONLY"))))
                    .andReturn();
            assertThat(created.getResponse().getStatus()).isEqualTo(201);
        }

        @Test
        @DisplayName("AC-11: 匿名名義で FOLLOWERS_ONLY を作成すると 400 で、記事は作られない")
        void ac11_匿名名義の作成は400() throws Exception {
            Long profile = socialProfile(a);
            long before = countPostsOf(a);

            MvcResult result = mockMvc.perform(post(MY_LIST).with(user(a.toString()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("title", "匿名", "body", "本文", "visibility", "FOLLOWERS_ONLY",
                            "socialProfileId", profile))))
                    .andReturn();

            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(countPostsOf(a)).isEqualTo(before);
        }

        @Test
        @DisplayName("AC-11: チーム記事を FOLLOWERS_ONLY で作成すると 400（対照: PUBLIC は 201）")
        void ac11_チーム記事の作成は400() throws Exception {
            Long team = writableTeam;
            MembershipTestHelper.insertMembership(em, a, ScopeType.TEAM, team, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, a, "ADMIN", team, null);
            em.flush();

            MvcResult control = mockMvc.perform(post("/api/v1/blog/posts").with(user(a.toString()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("teamId", team.toString(), "title", "公開", "body", "本文",
                            "visibility", "PUBLIC"))))
                    .andReturn();
            assertThat(control.getResponse().getStatus()).as("前提: チーム記事は作成できる").isEqualTo(201);

            MvcResult result = mockMvc.perform(post("/api/v1/blog/posts").with(user(a.toString()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("teamId", team.toString(), "title", "フォロワー限定", "body", "本文",
                            "visibility", "FOLLOWERS_ONLY"))))
                    .andReturn();
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
        }

        @Test
        @DisplayName("AC-11: 匿名名義の記事を FOLLOWERS_ONLY に更新すると 400 で、記事は変わらない")
        void ac11_匿名名義の更新は400() throws Exception {
            Long profile = socialProfile(a);
            BlogPostEntity anon = anonymousPost(a, profile, Visibility.PRIVATE);
            em.flush();
            Long id = anon.getId();
            List<String> before = rowOf(id); // 依頼前に DB の値を退避（管理 Entity とは比べない）

            MvcResult result = mockMvc.perform(put(MY_DETAIL, id).with(user(a.toString()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("title", "書き換えた題", "body", "書き換えた本文",
                            "visibility", "FOLLOWERS_ONLY", "version", versionOf(id)))))
                    .andReturn();

            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(rowOf(id)).as("題・本文・公開範囲・状態・版は依頼前と同じ").isEqualTo(before);
            assertThat(before.get(2)).isEqualTo("PRIVATE");
        }

        @Test
        @DisplayName("AC-11: 複製元が匿名名義の FOLLOWERS_ONLY なら複製は 400 で、記事は増えない")
        void ac11_匿名名義の複製は400() throws Exception {
            Long profile = socialProfile(a);
            BlogPostEntity anon = anonymousPost(a, profile, Visibility.FOLLOWERS_ONLY);
            em.flush();
            long before = countPostsOf(a);

            MvcResult result = mockMvc.perform(post("/api/v1/blog/posts/{id}/duplicate", anon.getId())
                    .with(user(a.toString()))).andReturn();

            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(countPostsOf(a)).isEqualTo(before);
        }

        @Test
        @DisplayName("AC-12 / AC-43: 公開応答には identity・socialProfileId が無く、作者向けのマイ記事には identity が出る")
        void ac12_公開応答に新しいフィールドが無い() throws Exception {
            BlogPostEntity pub = personalPost(a, Visibility.PUBLIC, PostStatus.PUBLISHED);
            em.flush();

            JsonNode publicDetail = objectMapper.readTree(
                    userDetail(n, a, pub.getSlug()).getResponse().getContentAsString());
            JsonNode followerDetail = objectMapper.readTree(
                    userDetail(f, a, p.getSlug()).getResponse().getContentAsString());
            for (JsonNode node : List.of(publicDetail, followerDetail, okList(f, a, 0, 20))) {
                assertThat(node.findValue("identity")).as("公開応答に identity が無い").isNull();
                assertThat(node.findValue("socialProfileId")).as("公開応答に socialProfileId が無い").isNull();
            }
            // 変更前（86a2f30f、identity 追加前）の公開応答のキー経路の固定スナップショット。
            // 公開応答の DTO（BlogPostResponse）に新しいフィールドが付けば、PUBLIC・FOLLOWERS_ONLY の両方で赤になる。
            assertThat(keyPaths(publicDetail.path("data"), ""))
                    .as("PUBLIC 記事の公開詳細は変更前のスナップショットと一致する")
                    .containsExactlyInAnyOrderElementsOf(PUBLIC_DETAIL_SNAPSHOT);
            assertThat(keyPaths(followerDetail.path("data"), ""))
                    .as("フォロワー向け詳細も同じスナップショットと一致する")
                    .containsExactlyInAnyOrderElementsOf(PUBLIC_DETAIL_SNAPSHOT);
            JsonNode list = okList(f, a, 0, 20);
            for (JsonNode item : list.path("data")) {
                assertThat(keyPaths(item, "")).as("一覧の各要素も同じスナップショットと一致する")
                        .containsExactlyInAnyOrderElementsOf(PUBLIC_LIST_ITEM_SNAPSHOT);
            }

            JsonNode mine = objectMapper.readTree(myDetail(a, p.getId()).getResponse().getContentAsString());
            assertThat(mine.findValue("identity")).isNotNull();
            assertThat(mine.findValue("identity").asText()).isEqualTo("REAL_NAME");
        }

        @Test
        @DisplayName("AC-43: 匿名名義の記事のマイ記事応答は identity=SOCIAL_PROFILE（プロフィール ID は返さない）。他人が取得すると 404")
        void ac43_identity() throws Exception {
            Long profile = socialProfile(a);
            BlogPostEntity anon = anonymousPost(a, profile, Visibility.PRIVATE);
            em.flush();

            JsonNode mine = objectMapper.readTree(myDetail(a, anon.getId()).getResponse().getContentAsString());
            assertThat(mine.findValue("identity")).isNotNull();
            assertThat(mine.findValue("identity").asText()).isEqualTo("SOCIAL_PROFILE");
            assertThat(mine.findValue("socialProfileId")).isNull();
            assertThat(status(myDetail(f, anon.getId()))).isEqualTo(404);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // C. ブロック（AC-13 / AC-16）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("C. ブロック")
    class Blocking {

        @ParameterizedTest(name = "A がブロックした側={0}")
        @ValueSource(booleans = {true, false})
        @DisplayName("AC-13: どちら向きのブロックでも F は P を見られない（一覧・詳細・汎用 slug・リアクション）。フォロー行が残っていても同じ")
        void ac13_ブロック中は見えない(boolean authorBlocks) throws Exception {
            em.persist(UserBlockEntity.builder()
                    .blockerId(authorBlocks ? a : f).blockedId(authorBlocks ? f : a).build());
            em.flush();

            assertThat(slugs(okList(f, a, 0, 20))).doesNotContain(p.getSlug());
            assertThat(status(userDetail(f, a, p.getSlug()))).isEqualTo(404);
            assertThat(status(genericDetail(f, p.getSlug(), a.toString()))).isEqualTo(404);
            assertThat(status(reaction(f, p.getId()))).isEqualTo(404);
        }

        @Test
        @DisplayName("AC-16 / AC-26: API でブロックすると直後に見えなくなり、ブロックを解除しても見えないまま（フォローは戻らない）")
        void ac16_ブロック解除でも戻らない() throws Exception {
            assertThat(status(userDetail(f, a, p.getSlug()))).as("前提: ブロック前は見える").isEqualTo(200);

            MvcResult blocked = mockMvc.perform(post("/api/v1/users/blocks").with(user(a.toString()))
                    .contentType(MediaType.APPLICATION_JSON).content(json(Map.of("blocked_id", f)))).andReturn();
            assertThat(blocked.getResponse().getStatus()).isEqualTo(201);
            assertThat(status(userDetail(f, a, p.getSlug()))).isEqualTo(404);

            MvcResult unblocked = mockMvc.perform(delete("/api/v1/users/blocks/{id}", f)
                    .with(user(a.toString()))).andReturn();
            assertThat(unblocked.getResponse().getStatus()).isEqualTo(204);
            em.flush();
            em.clear();

            assertThat(slugs(okList(f, a, 0, 20))).doesNotContain(p.getSlug());
            assertThat(status(userDetail(f, a, p.getSlug()))).isEqualTo(404);
            assertThat(countUserFollows(f, a)).as("ブロック成立時にフォローは自動解除されている").isZero();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // D. 退会・凍結（AC-19 / AC-21 / AC-23 / AC-23b）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("D. 退会申請・凍結")
    class AccountState {

        @Test
        @DisplayName("AC-19: A が退会を申請した直後は（フォロー行が残っていても）F に見えず、取り消せば再フォローなしで戻る")
        void ac19_退会申請と取消() throws Exception {
            assertThat(status(userDetail(f, a, p.getSlug()))).as("前提").isEqualTo(200);

            updateUser("UPDATE users SET deleted_at = NOW() WHERE id = :id", a);
            assertThat(countUserFollows(f, a)).as("退会申請中もフォロー行は残す").isEqualTo(1);
            assertThat(status(userDetail(f, a, p.getSlug()))).isEqualTo(404);
            // CMP-261218-1621: 退会受付中の作者の個人ブログ一覧は 404（CMS_001）。退会者の ID・記事を一覧で返さない
            assertThat(mockMvc.perform(get(USER_LIST, a).param("page", "0").param("size", "20")
                    .with(user(f.toString()))).andReturn().getResponse().getStatus()).isEqualTo(404);

            updateUser("UPDATE users SET deleted_at = NULL WHERE id = :id", a);
            assertThat(status(userDetail(f, a, p.getSlug()))).isEqualTo(200);
            assertThat(slugs(okList(f, a, 0, 20))).contains(p.getSlug());
        }

        @Test
        @DisplayName("AC-21: 閲覧者 F が退会を申請しても、トークンが残っていたと仮定して P は返らない")
        void ac21_閲覧者の退会申請() throws Exception {
            assertThat(status(userDetail(f, a, p.getSlug()))).as("前提").isEqualTo(200);
            updateUser("UPDATE users SET deleted_at = NOW() WHERE id = :id", f);

            assertThat(slugs(okList(f, a, 0, 20))).doesNotContain(p.getSlug());
            assertThat(status(userDetail(f, a, p.getSlug()))).isEqualTo(404);
        }

        @ParameterizedTest(name = "凍結するのは作者={0}")
        @ValueSource(booleans = {true, false})
        @DisplayName("AC-23: F が A をフォローした状態で A か F を凍結すると見えなくなり、凍結を解けば再フォローなしで戻る")
        void ac23_凍結と解除(boolean freezeAuthor) throws Exception {
            assertThat(status(userDetail(f, a, p.getSlug()))).as("前提: 凍結前は見える").isEqualTo(200);
            Long frozen = freezeAuthor ? a : f;

            updateUser("UPDATE users SET status = 'FROZEN' WHERE id = :id", frozen);
            assertThat(status(userDetail(f, a, p.getSlug()))).isEqualTo(404);
            assertThat(slugs(okList(f, a, 0, 20))).doesNotContain(p.getSlug());

            updateUser("UPDATE users SET status = 'ACTIVE' WHERE id = :id", frozen);
            assertThat(status(userDetail(f, a, p.getSlug()))).isEqualTo(200);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"ARCHIVED", "DECEASED", "RELOCATED", "PENDING_VERIFICATION", "PENDING_PARENTAL_CONSENT"})
        @DisplayName("§1.3: 作者が ACTIVE 以外の状態なら F に見えない（有効の定義は status=ACTIVE かつ deleted_at IS NULL）")
        void 有効でない作者(String userStatus) throws Exception {
            assertThat(status(userDetail(f, a, p.getSlug()))).as("前提").isEqualTo(200);
            updateUser("UPDATE users SET status = '" + userStatus + "' WHERE id = :id", a);

            assertThat(status(userDetail(f, a, p.getSlug()))).isEqualTo(404);
        }

        @Test
        @DisplayName("AC-23b: 凍結中の作者の既存トークンで P を取得した結果は、自分の PRIVATE 記事を取得した結果と一致する")
        void ac23b_凍結作者の既存トークン() throws Exception {
            BlogPostEntity priv = personalPost(a, Visibility.PRIVATE, PostStatus.PUBLISHED);
            em.flush();
            updateUser("UPDATE users SET status = 'FROZEN' WHERE id = :id", a);

            assertThat(status(userDetail(a, a, p.getSlug())))
                    .isEqualTo(status(userDetail(a, a, priv.getSlug())));
            assertThat(status(myDetail(a, p.getId()))).isEqualTo(status(myDetail(a, priv.getId())));
            JsonNode list = okList(a, a, 0, 20);
            assertThat(slugs(list).contains(p.getSlug())).isEqualTo(slugs(list).contains(priv.getSlug()));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // E. 失効・状態遷移（AC-24〜AC-26）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("E. 失効・状態遷移")
    class Transitions {

        @Test
        @DisplayName("AC-24: フォロー解除の直後から一覧・total・totalPages・詳細で P が消え、再フォローで戻る")
        void ac24_解除と再フォロー() throws Exception {
            JsonNode before = okList(f, a, 0, 20);
            assertThat(before.path("meta").path("total").asLong()).as("前提").isEqualTo(1);

            MvcResult unfollow = mockMvc.perform(delete("/api/v1/social/follows")
                    .param("followedType", "USER").param("followedId", a.toString())
                    .with(user(f.toString()))).andReturn();
            assertThat(unfollow.getResponse().getStatus()).isEqualTo(204);
            JsonNode after = okList(f, a, 0, 20);
            assertThat(after.path("meta").path("total").asLong()).isZero();
            assertThat(after.path("meta").path("totalPages").asLong()).isZero();
            assertThat(status(userDetail(f, a, p.getSlug()))).isEqualTo(404);

            MvcResult refollow = mockMvc.perform(post("/api/v1/social/follows").with(user(f.toString()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("followedType", "USER", "followedId", a)))).andReturn();
            assertThat(refollow.getResponse().getStatus()).isEqualTo(201);
            assertThat(okList(f, a, 0, 20).path("meta").path("total").asLong()).isEqualTo(1);
            assertThat(status(userDetail(f, a, p.getSlug()))).isEqualTo(200);
        }

        @Test
        @DisplayName("AC-25: F が閲覧した直後に N が取得しても N には見えない")
        void ac25_閲覧者ごとに独立() throws Exception {
            assertThat(status(userDetail(f, a, p.getSlug()))).isEqualTo(200);
            assertThat(slugs(okList(f, a, 0, 20))).contains(p.getSlug());

            assertThat(status(userDetail(n, a, p.getSlug()))).isEqualTo(404);
            assertThat(slugs(okList(n, a, 0, 20))).doesNotContain(p.getSlug());
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"PRIVATE", "UNPUBLISHED", "DELETED"})
        @DisplayName("AC-26: PRIVATE への変更・UNPUBLISHED への変更・論理削除の直後に P は F に見えなくなる")
        void ac26_状態変更で失効(String change) throws Exception {
            assertThat(status(userDetail(f, a, p.getSlug()))).as("前提").isEqualTo(200);
            String sql = switch (change) {
                case "PRIVATE" -> "UPDATE blog_posts SET visibility = 'PRIVATE' WHERE id = :id";
                case "UNPUBLISHED" -> "UPDATE blog_posts SET status = 'UNPUBLISHED' WHERE id = :id";
                default -> "UPDATE blog_posts SET deleted_at = NOW() WHERE id = :id";
            };
            em.createNativeQuery(sql).setParameter("id", p.getId()).executeUpdate();
            em.flush();
            em.clear();

            assertThat(status(userDetail(f, a, p.getSlug()))).isEqualTo(404);
            assertThat(slugs(okList(f, a, 0, 20))).doesNotContain(p.getSlug());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // F. 存在秘匿と書込（AC-27〜AC-30）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("F. 存在秘匿と書込")
    class ExistenceHidingAndWrites {

        @Test
        @DisplayName("AC-27: 別ユーザーの ID と P の slug の組み合わせは F にも N にも 404")
        void ac27_別ユーザーIDとslug() throws Exception {
            for (Long viewer : List.of(f, n)) {
                assertThat(status(userDetail(viewer, n, p.getSlug()))).as("viewer " + viewer).isEqualTo(404);
                assertThat(status(genericDetail(viewer, p.getSlug(), n.toString()))).isEqualTo(404);
            }
        }

        @Test
        @DisplayName("AC-28: マイ記事の ID で P を取得しようとすると F にも N にも 404")
        void ac28_マイ記事ID() throws Exception {
            assertThat(status(myDetail(f, p.getId()))).isEqualTo(404);
            assertThat(status(myDetail(n, p.getId()))).isEqualTo(404);
        }

        @Test
        @DisplayName("AC-29: リアクションは F なら処理され、N には 404")
        void ac29_リアクション() throws Exception {
            assertThat(status(reaction(f, p.getId()))).isBetween(200, 201);
            assertThat(status(reaction(n, p.getId()))).isEqualTo(404);
        }

        @Test
        @DisplayName("AC-30: 更新・削除・状態変更・複製は F には 403、N には 404 で、記事は変わらない")
        void ac30_書込の門() throws Exception {
            List<String> before = rowOf(p.getId()); // 依頼前に DB の値を退避（管理 Entity とは比べない）
            String update = json(Map.of("title", "改ざん", "body", "改ざん", "visibility", "PUBLIC",
                    "version", p.getVersion()));
            String publish = json(Map.of("status", "DRAFT"));
            for (Map.Entry<Long, Integer> e : Map.of(f, 403, n, 404).entrySet()) {
                Long viewer = e.getKey();
                int expected = e.getValue();
                assertThat(status(mockMvc.perform(put("/api/v1/blog/posts/{id}", p.getId())
                        .with(user(viewer.toString())).contentType(MediaType.APPLICATION_JSON).content(update))
                        .andReturn())).as("update " + viewer).isEqualTo(expected);
                assertThat(status(mockMvc.perform(patch("/api/v1/blog/posts/{id}/publish", p.getId())
                        .with(user(viewer.toString())).contentType(MediaType.APPLICATION_JSON).content(publish))
                        .andReturn())).as("publish " + viewer).isEqualTo(expected);
                assertThat(status(mockMvc.perform(post("/api/v1/blog/posts/{id}/duplicate", p.getId())
                        .with(user(viewer.toString()))).andReturn())).as("duplicate " + viewer).isEqualTo(expected);
                assertThat(status(mockMvc.perform(delete("/api/v1/blog/posts/{id}", p.getId())
                        .with(user(viewer.toString()))).andReturn())).as("delete " + viewer).isEqualTo(expected);
            }
            assertThat(rowOf(p.getId())).as("題・本文・公開範囲・状態・版は依頼前と同じ").isEqualTo(before);
            assertThat(before.get(2)).isEqualTo("FOLLOWERS_ONLY");
            assertThat(before.get(3)).isEqualTo("PUBLISHED");
            Object deletedAt = em.createNativeQuery("SELECT deleted_at FROM blog_posts WHERE id = :id")
                    .setParameter("id", p.getId()).getSingleResult();
            assertThat(deletedAt).isNull();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // G. 一覧の契約（AC-31〜AC-33）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("G. 一覧の契約")
    class ListingContract {

        @Test
        @DisplayName("AC-31: 全件が見えないとき 200・空配列・total=0・totalPages=0")
        void ac31_全件不可視() throws Exception {
            personalPost(a, Visibility.FOLLOWERS_ONLY, PostStatus.PUBLISHED);
            personalPost(a, Visibility.PRIVATE, PostStatus.PUBLISHED);
            em.flush();

            JsonNode body = okList(n, a, 0, 20);
            assertThat(body.path("data").isArray()).isTrue();
            assertThat(body.path("data")).isEmpty();
            assertThat(body.path("meta").path("total").asLong()).isZero();
            assertThat(body.path("meta").path("totalPages").asLong()).isZero();
        }

        @Test
        @DisplayName("AC-32: PUBLIC・PRIVATE・FOLLOWERS_ONLY が混在する一覧で、F・N・A それぞれの件数と順序が正しい")
        void ac32_混在一覧() throws Exception {
            // P（setUp）を最古にし、新しい順に並ぶことを検査する
            setCreatedAt(p, LocalDateTime.now().minusDays(10));
            BlogPostEntity pub1 = personalPost(a, Visibility.PUBLIC, PostStatus.PUBLISHED);
            BlogPostEntity priv = personalPost(a, Visibility.PRIVATE, PostStatus.PUBLISHED);
            BlogPostEntity fo2 = personalPost(a, Visibility.FOLLOWERS_ONLY, PostStatus.PUBLISHED);
            BlogPostEntity pub2 = personalPost(a, Visibility.PUBLIC, PostStatus.PUBLISHED);
            em.flush();
            setCreatedAt(pub1, LocalDateTime.now().minusDays(8));
            setCreatedAt(priv, LocalDateTime.now().minusDays(6));
            setCreatedAt(fo2, LocalDateTime.now().minusDays(4));
            setCreatedAt(pub2, LocalDateTime.now().minusDays(2));

            JsonNode byF = okList(f, a, 0, 20);
            assertThat(byF.path("meta").path("total").asLong()).isEqualTo(4);
            assertThat(orderedSlugs(byF)).containsExactly(pub2.getSlug(), fo2.getSlug(), pub1.getSlug(), p.getSlug());

            JsonNode byN = okList(n, a, 0, 20);
            assertThat(byN.path("meta").path("total").asLong()).isEqualTo(2);
            assertThat(orderedSlugs(byN)).containsExactly(pub2.getSlug(), pub1.getSlug());

            JsonNode byA = okList(a, a, 0, 20);
            assertThat(byA.path("meta").path("total").asLong()).isEqualTo(5);
            assertThat(orderedSlugs(byA)).containsExactly(
                    pub2.getSlug(), fo2.getSlug(), priv.getSlug(), pub1.getSlug(), p.getSlug());
        }

        @ParameterizedTest(name = "FOLLOWERS_ONLY {0} 件")
        @ValueSource(ints = {99, 100, 101})
        @DisplayName("AC-33: 99・100・101 件の境界で、重複・欠落が無く、最終ページと範囲外のページも正しい")
        void ac33_ページ境界(int count) throws Exception {
            em.createNativeQuery("UPDATE blog_posts SET deleted_at = NOW() WHERE id = :id")
                    .setParameter("id", p.getId()).executeUpdate();
            Set<String> expected = new LinkedHashSet<>();
            for (int i = 0; i < count; i++) {
                expected.add(personalPost(a, Visibility.FOLLOWERS_ONLY, PostStatus.PUBLISHED).getSlug());
                if (i % 7 == 0) {
                    personalPost(a, Visibility.PRIVATE, PostStatus.PUBLISHED); // F に見えない行を混ぜる
                }
            }
            em.flush();
            em.clear();

            int size = 20;
            int pages = (count + size - 1) / size;
            List<String> seen = new ArrayList<>();
            for (int page = 0; page < pages; page++) {
                JsonNode body = okList(f, a, page, size);
                assertThat(body.path("meta").path("total").asLong()).isEqualTo(count);
                assertThat(body.path("meta").path("totalPages").asLong()).isEqualTo(pages);
                int expectedSize = page == pages - 1 ? count - size * (pages - 1) : size;
                assertThat(body.path("data")).as("page " + page).hasSize(expectedSize);
                seen.addAll(orderedSlugs(body));
            }
            assertThat(seen).doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(expected);
            JsonNode outOfRange = okList(f, a, pages, size);
            assertThat(outOfRange.path("data")).isEmpty();
            assertThat(outOfRange.path("meta").path("total").asLong()).isEqualTo(count);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // H. N+1・配線（AC-34 / AC-35 / AC-38）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("H. 照会本数と配線")
    class QueriesAndWiring {

        private final Pattern followsSql = Pattern.compile("(?is)^\\s*select\\b.*\\bfrom\\s+`?follows`?\\b");
        private final Pattern blocksSql = Pattern.compile("(?is)^\\s*select\\b.*\\bfrom\\s+`?user_blocks`?\\b");

        @Test
        @DisplayName("AC-35: 個人ブログ一覧は走査のひと固まり（max(100,size) 件）ごとにフォロー・ブロック照会が各 1 本以下")
        void ac35_走査ごとの照会本数() throws Exception {
            for (int i = 0; i < 249; i++) {
                personalPost(a, Visibility.FOLLOWERS_ONLY, PostStatus.PUBLISHED);
            }
            em.flush();
            em.clear();
            int chunks = 3; // 250 件 / 100

            for (Long viewer : List.of(f, n)) {
                List<String> statements;
                try (BoundSqlCapture.Window window = BoundSqlCapture.open()) {
                    okList(viewer, a, 0, 20);
                    statements = window.statements();
                }
                long follows = statements.stream().filter(sql -> followsSql.matcher(sql).find()).count();
                long blocks = statements.stream().filter(sql -> blocksSql.matcher(sql).find()).count();
                assertThat(follows).as("follows 照会 viewer=" + viewer).isLessThanOrEqualTo(chunks);
                assertThat(blocks).as("user_blocks 照会 viewer=" + viewer).isLessThanOrEqualTo(chunks);
            }
            assertThat(okList(f, a, 0, 20).path("meta").path("total").asLong()).as("前提: F には全件").isEqualTo(250);
        }

        @Test
        @DisplayName("AC-38: BlogPostVisibilityResolver に SPI の実体（FollowReadabilityQueryImpl）が注入される")
        void ac38_配線() {
            Object resolver = AopUtils.isAopProxy(blogPostVisibilityResolver)
                    ? org.springframework.test.util.AopTestUtils.getUltimateTargetObject(blogPostVisibilityResolver)
                    : blogPostVisibilityResolver;
            Object spi = ReflectionTestUtils.getField(resolver, AbstractContentVisibilityResolver.class,
                    "followBatchService");
            assertThat(spi).isInstanceOf(FollowBatchService.class);
            assertThat(org.springframework.test.util.AopTestUtils.<Object>getUltimateTargetObject(spi))
                    .isInstanceOf(FollowReadabilityQueryImpl.class);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // I. 検分の差し戻し対応（AC-8・9・10・11・13・37）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("I. コルクボード経路（AC-10 / AC-13）")
    class Corkboard {

        @Test
        @DisplayName("AC-10: 匿名名義の FOLLOWERS_ONLY を F・N がピン留めしても、コルクボードでは閲覧不可（isAccessible=false・遷移先なし・題名を出さない）。A のピンは閲覧可。対照: F のピンした P は閲覧可")
        void ac10_匿名名義はコルクボードでも作者のみ() throws Exception {
            Long profile = socialProfile(a);
            BlogPostEntity anon = anonymousPost(a, profile, Visibility.FOLLOWERS_ONLY);
            pinBlogPost(f, p.getId());
            pinBlogPost(f, anon.getId());
            pinBlogPost(n, anon.getId());
            pinBlogPost(a, anon.getId());
            em.flush();

            assertThat(pinnedAccessible(f, p.getId())).as("対照: フォロワーのピンした P は閲覧可").isTrue();
            assertThat(pinnedAccessible(f, anon.getId())).as("F").isFalse();
            assertThat(pinnedAccessible(n, anon.getId())).as("N").isFalse();
            assertThat(pinnedAccessible(a, anon.getId())).as("作者 A").isTrue();
            for (Long viewer : List.of(f, n)) {
                String body = pinnedCards(viewer).getResponse().getContentAsString();
                assertThat(body).doesNotContain(anon.getTitle()).doesNotContain(anon.getSlug());
            }
        }

        @ParameterizedTest(name = "A がブロックした側={0}")
        @ValueSource(booleans = {true, false})
        @DisplayName("AC-13: どちら向きのブロックでも、F がピン留めした P はコルクボードで閲覧不可になる（フォロー行が残っていても同じ）")
        void ac13_ブロック中はコルクボードでも見えない(boolean authorBlocks) throws Exception {
            pinBlogPost(f, p.getId());
            em.flush();
            assertThat(pinnedAccessible(f, p.getId())).as("前提: ブロック前は閲覧可").isTrue();

            em.persist(UserBlockEntity.builder()
                    .blockerId(authorBlocks ? a : f).blockedId(authorBlocks ? f : a).build());
            em.flush();

            assertThat(countUserFollows(f, a)).as("フォロー行は残したまま").isEqualTo(1);
            assertThat(pinnedAccessible(f, p.getId())).isFalse();
            assertThat(pinnedCards(f).getResponse().getContentAsString()).doesNotContain(p.getTitle());
        }
    }

    @Nested
    @DisplayName("J. 状態別・スコープ別（AC-8 / AC-9）")
    class StatusAndScope {

        @Test
        @DisplayName("AC-8: P が ARCHIVED のとき、F にも N にも見えず（一覧・詳細）、作者本人だけが判定上は見える")
        void ac8_ARCHIVEDの個人記事() throws Exception {
            BlogPostEntity archived = personalPost(a, Visibility.FOLLOWERS_ONLY, PostStatus.ARCHIVED);
            em.flush();

            for (Long viewer : List.of(f, n)) {
                assertThat(slugs(okList(viewer, a, 0, 20))).as("viewer " + viewer).doesNotContain(archived.getSlug());
                assertThat(status(userDetail(viewer, a, archived.getSlug()))).as("viewer " + viewer).isEqualTo(404);
                assertThat(blogPostVisibilityResolver.canView(archived.getId(), viewer)).as("viewer " + viewer).isFalse();
            }
            assertThat(blogPostVisibilityResolver.canView(archived.getId(), a)).as("作者本人").isTrue();
            assertThat(blogPostVisibilityResolver.canView(p.getId(), f)).as("対照: PUBLISHED の P は F に見える").isTrue();
        }

        @ParameterizedTest(name = "{0} × {1}")
        @org.junit.jupiter.params.provider.MethodSource("com.mannschaft.app.cms.PersonalBlogFollowersOnlyIT#scopeStatusMatrix")
        @DisplayName("AC-9: チーム・組織の FOLLOWERS_ONLY は、PUBLISHED と ARCHIVED は誰にも（作者・作者のフォロワー・副管理者・SYSTEM_ADMIN）見えず、DRAFT 群は作者だけ。対照: 同じスコープの PUBLIC × PUBLISHED はフォロワーに見える")
        void ac9_チーム組織の状態別(String scopeKind, PostStatus postStatus) throws Exception {
            Long deputy = saveUser("deputy-" + scopeKind);
            Long scopeId;
            if ("TEAM".equals(scopeKind)) {
                scopeId = TeamOrgFixtureHelper.insertTeam(em, "AC9 チーム", "fo-ac9-team-" + key);
                MembershipTestHelper.insertMembership(em, a, ScopeType.TEAM, scopeId, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, a, "ADMIN", scopeId, null);
                MembershipTestHelper.insertMembership(em, f, ScopeType.TEAM, scopeId, RoleKind.MEMBER);
                MembershipTestHelper.insertMembership(em, deputy, ScopeType.TEAM, scopeId, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, deputy, "DEPUTY_ADMIN", scopeId, null);
            } else {
                scopeId = TeamOrgFixtureHelper.insertOrganization(em, "AC9 組織", "fo-ac9-org-" + key);
                MembershipTestHelper.insertMembership(em, a, ScopeType.ORGANIZATION, scopeId, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, a, "ADMIN", null, scopeId);
                MembershipTestHelper.insertMembership(em, f, ScopeType.ORGANIZATION, scopeId, RoleKind.MEMBER);
                MembershipTestHelper.insertMembership(em, deputy, ScopeType.ORGANIZATION, scopeId, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, deputy, "DEPUTY_ADMIN", null, scopeId);
            }
            BlogPostEntity scoped = scopedPost(a, scopeKind, scopeId, Visibility.FOLLOWERS_ONLY, postStatus);
            BlogPostEntity control = scopedPost(a, scopeKind, scopeId, Visibility.PUBLIC, PostStatus.PUBLISHED);
            em.flush();

            assertThat(blogPostVisibilityResolver.canView(control.getId(), f)).as("対照: 同じスコープの PUBLIC").isTrue();
            boolean draftGroup = postStatus != PostStatus.PUBLISHED && postStatus != PostStatus.ARCHIVED;
            assertThat(blogPostVisibilityResolver.canView(scoped.getId(), a)).as("作者").isEqualTo(draftGroup);
            for (Long viewer : List.of(f, n, deputy, s)) {
                assertThat(blogPostVisibilityResolver.canView(scoped.getId(), viewer)).as("viewer " + viewer).isFalse();
                assertThat(blogPostVisibilityResolver.filterAccessible(List.of(scoped.getId(), control.getId()), viewer))
                        .as("一括 viewer " + viewer).doesNotContain(scoped.getId());
            }
        }
    }

    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> scopeStatusMatrix() {
        List<org.junit.jupiter.params.provider.Arguments> args = new ArrayList<>();
        for (String scope : List.of("TEAM", "ORGANIZATION")) {
            for (PostStatus st : List.of(PostStatus.PUBLISHED, PostStatus.DRAFT, PostStatus.UNPUBLISHED,
                    PostStatus.ARCHIVED)) {
                args.add(org.junit.jupiter.params.provider.Arguments.of(scope, st));
            }
        }
        return args.stream();
    }

    @Nested
    @DisplayName("K. チーム・組織記事の作成・更新・複製（AC-11）")
    class ScopedWrites {

        private Long scopeOf(String scopeKind) {
            if ("TEAM".equals(scopeKind)) {
                Long team = writableTeam;
                MembershipTestHelper.insertMembership(em, a, ScopeType.TEAM, team, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, a, "ADMIN", team, null);
                em.flush();
                return team;
            }
            Long org = writableOrganization;
            MembershipTestHelper.insertMembership(em, a, ScopeType.ORGANIZATION, org, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, a, "ADMIN", null, org);
            em.flush();
            return org;
        }

        private String scopeField(String scopeKind) {
            return "TEAM".equals(scopeKind) ? "teamId" : "organizationId";
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"TEAM", "ORGANIZATION"})
        @DisplayName("AC-11: チーム・組織記事を FOLLOWERS_ONLY で作成すると 400 CMS_035 で、記事は作られない（対照: PUBLIC は 201）")
        void ac11_作成(String scopeKind) throws Exception {
            Long scopeId = scopeOf(scopeKind);
            MvcResult control = mockMvc.perform(post("/api/v1/blog/posts").with(user(a.toString()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of(scopeField(scopeKind), scopeId.toString(), "title", "公開", "body", "本文",
                            "visibility", "PUBLIC")))).andReturn();
            assertThat(control.getResponse().getStatus()).as("前提: 作成できる作者").isEqualTo(201);
            long before = countPostsOf(a);

            Outcome result = outcome(mockMvc.perform(post("/api/v1/blog/posts").with(user(a.toString()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of(scopeField(scopeKind), scopeId.toString(), "title", "限定", "body", "本文",
                            "visibility", "FOLLOWERS_ONLY")))).andReturn());

            assertThat(result.status()).isEqualTo(400);
            assertThat(result.code()).isEqualTo("CMS_035");
            assertThat(countPostsOf(a)).isEqualTo(before);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"TEAM", "ORGANIZATION"})
        @DisplayName("AC-11: チーム・組織記事を FOLLOWERS_ONLY に更新すると 400 CMS_035 で、記事は変わらない（対照: PUBLIC のままの更新は 200）")
        void ac11_更新(String scopeKind) throws Exception {
            Long scopeId = scopeOf(scopeKind);
            BlogPostEntity post = scopedPost(a, scopeKind, scopeId, Visibility.PUBLIC, PostStatus.PUBLISHED);
            em.flush();
            Long id = post.getId();
            List<String> before = rowOf(id); // 依頼前に DB の値を退避（管理 Entity とは比べない）

            Outcome result = outcome(mockMvc.perform(put("/api/v1/blog/posts/{id}", id)
                    .with(user(a.toString())).contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("title", "限定へ", "body", "書き換えた本文", "visibility", "FOLLOWERS_ONLY",
                            "version", versionOf(id))))).andReturn());
            assertThat(result.status()).isEqualTo(400);
            assertThat(result.code()).isEqualTo("CMS_035");
            assertThat(rowOf(id)).as("題・本文・公開範囲・状態・版は依頼前と同じ").isEqualTo(before);
            assertThat(before.get(2)).isEqualTo("PUBLIC");

            MvcResult control = mockMvc.perform(put("/api/v1/blog/posts/{id}", id)
                    .with(user(a.toString())).contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("title", "題の変更", "body", before.get(1), "visibility", "PUBLIC",
                            "version", versionOf(id))))).andReturn();
            assertThat(control.getResponse().getStatus()).as("対照: 同じ作者・同じ経路の更新は通る").isEqualTo(200);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"TEAM", "ORGANIZATION"})
        @DisplayName("AC-11: 複製元がチーム・組織の FOLLOWERS_ONLY（既存行）なら複製は 400 CMS_035 で、記事は増えない（対照: PUBLIC の複製は 201）")
        void ac11_複製(String scopeKind) throws Exception {
            Long scopeId = scopeOf(scopeKind);
            BlogPostEntity legacy = scopedPost(a, scopeKind, scopeId, Visibility.FOLLOWERS_ONLY, PostStatus.PUBLISHED);
            BlogPostEntity pub = scopedPost(a, scopeKind, scopeId, Visibility.PUBLIC, PostStatus.PUBLISHED);
            em.flush();
            long before = countPostsOf(a);

            Outcome result = outcome(mockMvc.perform(post("/api/v1/blog/posts/{id}/duplicate", legacy.getId())
                    .with(user(a.toString()))).andReturn());
            assertThat(result.status()).isEqualTo(400);
            assertThat(result.code()).isEqualTo("CMS_035");
            assertThat(countPostsOf(a)).isEqualTo(before);

            MvcResult control = mockMvc.perform(post("/api/v1/blog/posts/{id}/duplicate", pub.getId())
                    .with(user(a.toString()))).andReturn();
            assertThat(control.getResponse().getStatus()).as("対照: 同じ作者の複製は通る").isEqualTo(201);
        }
    }

    @Nested
    @DisplayName("L. 照会失敗（AC-37 故障注入）")
    class SpiFailure {

        @Test
        @DisplayName("AC-37: SPI が例外を投げると、一覧・詳細・汎用 slug は 500 になり、本文・題名・slug・件数を応答に出さない")
        void ac37_照会失敗は500で漏らさない() throws Exception {
            Object resolver = org.springframework.test.util.AopTestUtils.getUltimateTargetObject(blogPostVisibilityResolver);
            Object original = ReflectionTestUtils.getField(resolver, "followBatchService");
            FollowBatchService failing = new FollowBatchService() {
                @Override
                public boolean isFollower(Long followerUserId, Long followeeUserId) {
                    throw new IllegalStateException("故障注入: follows 照会の失敗");
                }

                @Override
                public Set<Long> findReadableAuthorIds(Long viewerUserId, java.util.Collection<Long> authorUserIds) {
                    throw new IllegalStateException("故障注入: follows 照会の失敗");
                }
            };
            ReflectionTestUtils.setField(resolver, "followBatchService", failing);
            try {
                List<MvcResult> results = List.of(
                        mockMvc.perform(get(USER_LIST, a).param("page", "0").param("size", "20")
                                .with(user(f.toString()))).andReturn(),
                        mockMvc.perform(get(USER_LIST, a).param("page", "0").param("size", "20")
                                .with(user(n.toString()))).andReturn(),
                        userDetail(f, a, p.getSlug()),
                        genericDetail(f, p.getSlug(), a.toString()));
                for (MvcResult result : results) {
                    String body = result.getResponse().getContentAsString();
                    assertThat(result.getResponse().getStatus()).as(body).isEqualTo(500);
                    assertThat(body).doesNotContain(p.getTitle()).doesNotContain(p.getBody())
                            .doesNotContain(p.getSlug()).doesNotContain("\"total\"").doesNotContain("totalPages")
                            .doesNotContain("故障注入");
                }
            } finally {
                ReflectionTestUtils.setField(resolver, "followBatchService", original);
            }
            assertThat(status(userDetail(f, a, p.getSlug()))).as("復旧後は通常どおり見える").isEqualTo(200);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパ
    // ═════════════════════════════════════════════════════════════════════

    private record Outcome(int status, String code, String body) {
        Outcome withBody(String newBody) {
            return new Outcome(status, code, newBody);
        }
    }

    private Outcome outcome(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString();
        String code = null;
        if (!body.isBlank()) {
            JsonNode node = objectMapper.readTree(body).path("error").path("code");
            code = node.isMissingNode() || node.isNull() ? null : node.asText();
        }
        return new Outcome(result.getResponse().getStatus(), code, null);
    }

    private static int status(MvcResult result) {
        return result.getResponse().getStatus();
    }

    private MvcResult userDetail(Long viewer, Long owner, String slug) throws Exception {
        return mockMvc.perform(get(USER_DETAIL, owner, slug).with(user(viewer.toString()))).andReturn();
    }

    private MvcResult genericDetail(Long viewer, String slug, String userIdParam) throws Exception {
        return mockMvc.perform(get(GENERIC_DETAIL, slug).param("userId", userIdParam)
                .with(user(viewer.toString()))).andReturn();
    }

    private MvcResult myDetail(Long viewer, Long postId) throws Exception {
        return mockMvc.perform(get(MY_DETAIL, postId).with(user(viewer.toString()))).andReturn();
    }

    private MvcResult reaction(Long viewer, Long postId) throws Exception {
        return mockMvc.perform(post(REACTIONS, postId).with(user(viewer.toString()))).andReturn();
    }

    private JsonNode okList(Long viewer, Long owner, int page, int size) throws Exception {
        return okJson(get(USER_LIST, owner).param("page", Integer.toString(page))
                .param("size", Integer.toString(size)).with(user(viewer.toString())));
    }

    private JsonNode okJson(MockHttpServletRequestBuilder request) throws Exception {
        MvcResult result = mockMvc.perform(request).andReturn();
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString()).isEqualTo(200);
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private String json(Map<String, ?> body) throws Exception {
        return objectMapper.writeValueAsString(new LinkedHashMap<>(body));
    }

    private static Set<String> slugs(JsonNode body) {
        return new LinkedHashSet<>(orderedSlugs(body));
    }

    private static List<String> orderedSlugs(JsonNode body) {
        List<String> slugs = new ArrayList<>();
        for (JsonNode item : body.path("data")) {
            slugs.add(item.path("content").path("slug").asText());
        }
        return slugs;
    }

    /** JSON オブジェクトのキー経路（入れ子は「親.子」、配列は要素のキーを「親[].子」）を集める。 */
    private static Set<String> keyPaths(JsonNode node, String prefix) {
        Set<String> paths = new java.util.TreeSet<>();
        if (node.isObject()) {
            for (Iterator<Map.Entry<String, JsonNode>> it = node.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> e = it.next();
                String path = prefix.isEmpty() ? e.getKey() : prefix + "." + e.getKey();
                paths.add(path);
                paths.addAll(keyPaths(e.getValue(), path));
            }
        } else if (node.isArray()) {
            for (JsonNode element : node) {
                paths.addAll(keyPaths(element, prefix + "[]"));
            }
        }
        return paths;
    }

    private void updateUser(String sql, Long userId) {
        em.flush();
        em.createNativeQuery(sql).setParameter("id", userId).executeUpdate();
        em.flush();
        em.clear();
    }

    private void setCreatedAt(BlogPostEntity post, LocalDateTime at) {
        em.flush();
        em.createNativeQuery("UPDATE blog_posts SET created_at = :at WHERE id = :id")
                .setParameter("at", at).setParameter("id", post.getId()).executeUpdate();
        em.flush();
        em.clear();
    }

    private long countPostsOf(Long author) {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM blog_posts WHERE author_id = :a")
                .setParameter("a", author).getSingleResult()).longValue();
    }

    private long countUserFollows(Long follower, Long followed) {
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM follows WHERE follower_type = 'USER' "
                        + "AND follower_id = :f AND followed_type = 'USER' AND followed_id = :d")
                .setParameter("f", follower).setParameter("d", followed).getSingleResult()).longValue();
    }

    private void follow(Long follower, Long followed) {
        em.persist(FollowEntity.builder()
                .followerType(FollowerType.USER).followerId(follower)
                .followedType(FollowerType.USER).followedId(followed)
                .build());
    }

    private Long socialProfile(Long owner) {
        UserSocialProfileEntity profile = UserSocialProfileEntity.builder()
                .userId(owner).handle(("h" + key + owner).substring(0, Math.min(30, ("h" + key + owner).length())))
                .displayName("匿名名義").build();
        em.persist(profile);
        em.flush();
        return profile.getId();
    }

    private BlogPostEntity scopedPost(Long author, String scopeKind, Long scopeId, Visibility visibility,
                                      PostStatus status) {
        String slug = "fo-" + UUID.randomUUID();
        BlogPostEntity post = BlogPostEntity.builder()
                .teamId("TEAM".equals(scopeKind) ? scopeId : null)
                .organizationId("ORGANIZATION".equals(scopeKind) ? scopeId : null)
                .authorId(author)
                .title("記事 " + slug).slug(slug).body("本文 " + slug)
                .postType(PostType.BLOG).visibility(visibility).status(status)
                .readingTimeMinutes((short) 1)
                .build();
        em.persist(post);
        return post;
    }

    private void pinBlogPost(Long owner, Long postId) {
        com.mannschaft.app.corkboard.entity.CorkboardEntity board =
                com.mannschaft.app.corkboard.entity.CorkboardEntity.builder()
                        .scopeType("PERSONAL").ownerId(owner).name("マイボード " + owner).build();
        em.persist(board);
        em.flush();
        em.persist(com.mannschaft.app.corkboard.entity.CorkboardCardEntity.builder()
                .corkboardId(board.getId()).cardType("REFERENCE")
                .referenceType("BLOG_POST").referenceId(postId)
                .isPinned(true).pinnedAt(LocalDateTime.now()).createdBy(owner)
                .build());
    }

    private MvcResult pinnedCards(Long viewer) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/users/me/corkboards/pinned-cards").param("limit", "50")
                .with(user(viewer.toString()))).andReturn();
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString()).isEqualTo(200);
        return result;
    }

    /** ピン留め横断一覧で、postId を参照するカードの reference.isAccessible（遷移先の有無と一致することも確かめる）。 */
    private boolean pinnedAccessible(Long viewer, Long postId) throws Exception {
        em.flush();
        JsonNode items = objectMapper.readTree(pinnedCards(viewer).getResponse().getContentAsString())
                .path("data").path("items");
        Boolean found = null;
        for (JsonNode item : items) {
            JsonNode ref = item.path("reference");
            if ("BLOG_POST".equals(ref.path("type").asText()) && ref.path("id").asLong() == postId) {
                found = ref.path("isAccessible").asBoolean();
                assertThat(ref.path("navigateTo").isNull() || ref.path("navigateTo").isMissingNode())
                        .as("閲覧不可なら遷移先を出さない").isEqualTo(!found);
            }
        }
        assertThat(found).as("ピンしたカードが一覧にある viewer=" + viewer + " post=" + postId).isNotNull();
        return found;
    }

    private int versionOf(Long postId) {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT version FROM blog_posts WHERE id = :id")
                .setParameter("id", postId).getSingleResult()).intValue();
    }

    /**
     * DB の行の [title, body, visibility, status, version]。持続性コンテキストを flush/clear してから
     * native SQL で読むので、同一 TX の管理 Entity の値（依頼中に書き換えられうる）とは独立に比較できる。
     */
    private List<String> rowOf(Long postId) {
        em.flush();
        em.clear();
        Object[] row = (Object[]) em.createNativeQuery(
                        "SELECT title, body, visibility, status, version FROM blog_posts WHERE id = :id")
                .setParameter("id", postId).getSingleResult();
        List<String> values = new ArrayList<>();
        for (Object v : row) {
            values.add(String.valueOf(v));
        }
        return values;
    }

    private BlogPostEntity personalPost(Long author, Visibility visibility, PostStatus status) {
        return savePost(author, null, visibility, status);
    }

    private BlogPostEntity anonymousPost(Long author, Long socialProfileId, Visibility visibility) {
        return savePost(author, socialProfileId, visibility, PostStatus.PUBLISHED);
    }

    private BlogPostEntity savePost(Long author, Long socialProfileId, Visibility visibility, PostStatus status) {
        String slug = "fo-" + UUID.randomUUID();
        BlogPostEntity post = BlogPostEntity.builder()
                .userId(author).authorId(author).socialProfileId(socialProfileId)
                .title("記事 " + slug).slug(slug).body("本文 " + slug)
                .postType(PostType.BLOG).visibility(visibility).status(status)
                .readingTimeMinutes((short) 1)
                .build();
        em.persist(post);
        return post;
    }

    private Long saveUser(String role) {
        UserEntity entity = UserEntity.builder().email("fo-" + role + "-" + key + "@example.com")
                .lastName("試練").firstName(role).displayName("FO " + role).isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(entity);
        return entity.getId();
    }
}
