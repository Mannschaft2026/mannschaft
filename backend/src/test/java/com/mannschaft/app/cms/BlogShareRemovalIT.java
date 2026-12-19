package com.mannschaft.app.cms;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.cms.publication.BlogPublicationItSupport;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261216-1649 共有の撤去（掲載申請モデル PR2b）の旧経路の撤去（AC-60a〜60a-7。試練）。
 *
 * <p>撤去する旧 2 経路:</p>
 * <ul>
 *   <li>旧 POST {@code POST /api/v1/users/me/blog/posts/{id}/share}</li>
 *   <li>旧 DELETE {@code DELETE /api/v1/users/me/blog/posts/{id}/shares/{shareId}}</li>
 * </ul>
 *
 * <p>撤去後は、どのロール・記事 ID・本文・ID の境界でも、旧経路の応答が<b>同じ HTTP メソッドの存在しない経路</b>
 * （POST は {@code .../{id}/no-such-route}、DELETE は {@code .../{id}/no-such-route/{x}}）と区別できないこと
 * （経路の有無を漏らさないこと）を確かめる。「同じ」はステータスと応答本文（{@code error.code}・{@code error.message}・
 * {@code fieldErrors} の有無と項目名）の一致で判定する。</p>
 *
 * <p>旧 DELETE の {@code shareId} は代表値（{@code 1}・{@code 999999999}）を使う。IT の DB は Entity から作るので、
 * 撤去後は共有の表が無く、撤去前に実在した ID を作れない。実在した ID での確認は実機（AC-61h ①）で行う。</p>
 *
 * <p>登場人物は掲載申請の試練の土台（{@link BlogPublicationItSupport}）を使う。部長＝ADMIN、副部長A＝DEPUTY_ADMIN
 * （MANAGE_CONTENT あり）、副部長B＝DEPUTY_ADMIN（なし）、山田さん＝MEMBER、佐藤さん＝別の MEMBER、
 * 運営＝SYSTEM_ADMIN、協会＝山田さんが MEMBER の組織、野球部の部長＝別テナントの ADMIN。本クラスで、どこにも所属しない
 * 部外者と、野球部の部長が ADMIN の野球協会を足す。実 Security フィルタ・実 MySQL を通す。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261216-1649 共有の旧 2 経路の撤去（試練）")
class BlogShareRemovalIT extends BlogPublicationItSupport {

    private static final String OLD_SHARE = "/share";
    private static final String OLD_SHARES = "/shares/";
    private static final String NO_SUCH_ROUTE = "/no-such-route";
    private static final long MISSING_POST_ID = 999_999_999L;
    /** 旧 DELETE の shareId の代表値。 */
    private static final List<String> SHARE_IDS = List.of("1", "999999999");
    /** 記事 ID・shareId の境界（0・負・Long の最大・最大＋1・数字でない値）。 */
    private static final List<String> BOUNDARY_IDS = List.of("0", "-1", "9223372036854775807",
            "9223372036854775808", "abc");

    /** どこにも所属しないログイン者。 */
    private Long nobody;
    /** 野球部の部長が ADMIN の組織（別テナント）。 */
    private Long baseballAssociation;

    private long yamadaPost;
    private long satoDraft;
    private long soccerPost;
    private long associationPost;
    private long copyPost;

    @BeforeEach
    void setUpRemoval() {
        nobody = inTx((Supplier<Long>) () -> saveUser(c.key, "nobody", "部外", "者"));
        baseballAssociation = inTx((Supplier<Long>) () -> {
            Long org = TeamOrgFixtureHelper.insertOrganization(em, "野球協会", "pr-bba-" + c.key);
            MembershipTestHelper.insertUserRole(em, c.outsider, "ADMIN", null, org);
            MembershipTestHelper.insertMembership(em, c.outsider, ScopeType.ORGANIZATION, org, RoleKind.MEMBER);
            em.flush();
            return org;
        });
        yamadaPost = personalPost(c.yamada);
        satoDraft = personalPost(c.sato);
        soccerPost = scopePost(c.soccer, null, c.bucho, PostStatus.PUBLISHED, Visibility.PUBLIC,
                LocalDateTime.now().minusDays(1));
        associationPost = scopePost(null, c.association, c.kaicho, PostStatus.PUBLISHED, Visibility.PUBLIC,
                LocalDateTime.now().minusDays(1));
        copyPost = publishedTeamCopy(personalPost(c.yamada), Visibility.PUBLIC).copyId();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-60a: 自分の個人記事で旧 2 経路を叩くと 404 COMMON_005
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-60a 旧 2 経路は 404 COMMON_005")
    class Removed {

        @Test
        @DisplayName("AC-60a: 山田さんが自分の個人記事で旧 POST（teamId=サッカー部）を送ると 404 COMMON_005、旧 DELETE（shareId=1）も 404 COMMON_005。405・500 にならない")
        void 旧2経路は404() throws Exception {
            Response share = Response.of(oldPost(c.yamada, String.valueOf(yamadaPost), json(Map.of("teamId", c.soccer))));
            Response revoke = Response.of(oldDelete(c.yamada, String.valueOf(yamadaPost), "1"));

            assertThat(share.status()).as("旧 POST").isEqualTo(404);
            assertThat(share.code()).as("旧 POST").isEqualTo("COMMON_005");
            assertThat(revoke.status()).as("旧 DELETE").isEqualTo(404);
            assertThat(revoke.code()).as("旧 DELETE").isEqualTo("COMMON_005");
            assertThat(share).as("旧 POST は存在しない経路と同じ")
                    .isEqualTo(Response.of(noSuchPost(c.yamada, String.valueOf(yamadaPost), json(Map.of("teamId", c.soccer)))));
            assertThat(revoke).as("旧 DELETE は存在しない経路と同じ")
                    .isEqualTo(Response.of(noSuchDelete(c.yamada, String.valueOf(yamadaPost), "1")));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-60a-2: ロール横断 × 記事 ID
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-60a-2 ロール横断・他人の ID")
    class AcrossRoles {

        @Test
        @DisplayName("AC-60a-2: 部長・副部長A・副部長B・山田さん・部外者・運営 × 山田さんの個人記事・佐藤さんの下書き・サッカー部の直接記事・協会の直接記事・写し・存在しない ID の、旧 POST・旧 DELETE（shareId=1・999999999）は、どれも同じメソッドの存在しない経路と同じ応答")
        void ロール横断で存在しない経路と同じ() throws Exception {
            Map<String, Long> actors = new LinkedHashMap<>();
            actors.put("部長", c.bucho);
            actors.put("副部長A", c.deputyA);
            actors.put("副部長B", c.deputyB);
            actors.put("山田さん", c.yamada);
            actors.put("部外者", nobody);
            actors.put("運営", c.sysAdmin);
            Map<String, Long> posts = postsOf(
                    "山田さんの個人記事", yamadaPost, "佐藤さんの下書き", satoDraft, "サッカー部の直接記事", soccerPost,
                    "協会の直接記事", associationPost, "写し", copyPost, "存在しない ID", MISSING_POST_ID);
            String body = json(Map.of("teamId", c.soccer));

            List<String> mismatches = new ArrayList<>();
            for (Map.Entry<String, Long> actor : actors.entrySet()) {
                for (Map.Entry<String, Long> post : posts.entrySet()) {
                    String id = String.valueOf(post.getValue());
                    String label = actor.getKey() + " × " + post.getKey();
                    compare(mismatches, label + " 旧 POST", oldPost(actor.getValue(), id, body),
                            noSuchPost(actor.getValue(), id, body));
                    for (String shareId : SHARE_IDS) {
                        compare(mismatches, label + " 旧 DELETE shareId=" + shareId,
                                oldDelete(actor.getValue(), id, shareId), noSuchDelete(actor.getValue(), id, shareId));
                    }
                }
            }
            assertThat(mismatches).as("存在しない経路と区別できる組").isEmpty();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-60a-3: 未ログイン
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-60a-3 未ログイン")
    class Anonymous {

        @Test
        @DisplayName("AC-60a-3: 未ログインで旧 2 経路を叩くと 401 で、同じメソッドの存在しない経路と同じ応答")
        void 未ログインは401で存在しない経路と同じ() throws Exception {
            String id = String.valueOf(yamadaPost);
            String body = json(Map.of("teamId", c.soccer));
            Response share = Response.of(oldPost(null, id, body));
            Response revoke = Response.of(oldDelete(null, id, "1"));

            assertThat(share.status()).as("旧 POST").isEqualTo(401);
            assertThat(revoke.status()).as("旧 DELETE").isEqualTo(401);
            assertThat(share).as("旧 POST").isEqualTo(Response.of(noSuchPost(null, id, body)));
            assertThat(revoke).as("旧 DELETE").isEqualTo(Response.of(noSuchDelete(null, id, "1")));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-60a-4: 残る 11 経路と掲載申請は消えない
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-60a-4 残る 11 経路は消えない")
    class Remaining {

        @Test
        @DisplayName("AC-60a-4: PersonalBlogController に残る 11 経路は、山田さんの要求でどれも 404 COMMON_005・405 COMMON_004 にならない。掲載申請は 201")
        void 残る11経路は生きている() throws Exception {
            long published = personalPost(c.yamada, PostStatus.PUBLISHED, Visibility.PUBLIC,
                    LocalDateTime.now().minusDays(1));
            String slug = String.valueOf(postRow(published).get("slug"));
            int version = ((Number) postRow(yamadaPost).get("version")).intValue();
            long toDelete = personalPost(c.yamada);
            String users = "/api/v1/users";

            Map<String, MvcResult> results = new LinkedHashMap<>();
            results.put("GET /users/{userId}/blog/posts",
                    send(get(users + "/{userId}/blog/posts", c.yamada), c.yamada, null));
            results.put("GET /users/{userId}/blog/posts/{slug}",
                    send(get(users + "/{userId}/blog/posts/{slug}", c.yamada, slug), c.yamada, null));
            results.put("GET /users/me/blog/posts/{id}",
                    send(get(MY_POSTS + "/{id}", yamadaPost), c.yamada, null));
            results.put("GET /users/me/blog/posts", send(get(MY_POSTS), c.yamada, null));
            results.put("POST /users/me/blog/posts",
                    send(post(MY_POSTS), c.yamada, Map.of("title", "残る経路の確認", "body", "本文")));
            results.put("PUT /users/me/blog/posts/{id}",
                    send(put(MY_POSTS + "/{id}", yamadaPost), c.yamada,
                            Map.of("title", "直した題名", "body", "直した本文", "version", version)));
            results.put("DELETE /users/me/blog/posts/{id}",
                    send(delete(MY_POSTS + "/{id}", toDelete), c.yamada, null));
            results.put("PATCH /users/me/blog/posts/{id}/publish",
                    send(patch(MY_POSTS + "/{id}/publish", yamadaPost), c.yamada, Map.of("status", "PUBLISHED")));
            results.put("PATCH /users/me/blog/posts/{id}/self-review",
                    send(patch(MY_POSTS + "/{id}/self-review", yamadaPost), c.yamada, Map.of()));
            results.put("GET /users/me/blog/settings", send(get(users + "/me/blog/settings"), c.yamada, null));
            results.put("PUT /users/me/blog/settings", send(put(users + "/me/blog/settings"), c.yamada, Map.of()));

            assertThat(results).hasSize(11);
            List<String> gone = new ArrayList<>();
            for (Map.Entry<String, MvcResult> e : results.entrySet()) {
                String outcome = outcome(e.getValue());
                if (outcome.equals("404 COMMON_005") || outcome.equals("405 COMMON_004")) {
                    gone.add(e.getKey() + " → " + outcome);
                }
            }
            assertThat(gone).as("消えてしまった経路").isEmpty();

            long applyPost = personalPost(c.yamada);
            assertThat(outcome(apply(c.yamada, applyPost, toTeam(c.soccer, "MEMBERS_ONLY"))))
                    .as("掲載申請").isEqualTo("201");
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-60a-5: 空・null・両方指定の本文
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-60a-5 空・null・両方指定の本文")
    class Bodies {

        @Test
        @DisplayName("AC-60a-5: 旧 POST に {}・両方 null・両方指定・組織だけ・本文なし・JSON でない本文を送ると、どれも 404 COMMON_005 で存在しない経路と同じ。旧 DTO の 400 COMMON_001・shareTargetExactlyOne は返らない")
        void 本文の形に関わらず404() throws Exception {
            Map<String, Object> nulls = new LinkedHashMap<>();
            nulls.put("teamId", null);
            nulls.put("organizationId", null);
            Map<String, Object> both = new LinkedHashMap<>();
            both.put("teamId", c.soccer);
            both.put("organizationId", c.association);

            Map<String, Body> bodies = new LinkedHashMap<>();
            bodies.put("{}", new Body(MediaType.APPLICATION_JSON, "{}"));
            bodies.put("両方 null", new Body(MediaType.APPLICATION_JSON, json(nulls)));
            bodies.put("両方指定", new Body(MediaType.APPLICATION_JSON, json(both)));
            bodies.put("組織だけ", new Body(MediaType.APPLICATION_JSON, json(Map.of("organizationId", c.association))));
            bodies.put("本文なし", new Body(null, null));
            bodies.put("JSON でない本文", new Body(MediaType.TEXT_PLAIN, "teamId=" + c.soccer));

            String id = String.valueOf(yamadaPost);
            List<String> mismatches = new ArrayList<>();
            for (Map.Entry<String, Body> e : bodies.entrySet()) {
                Response old = Response.of(raw(post(MY_POSTS + "/" + id + OLD_SHARE), c.yamada, e.getValue()));
                Response none = Response.of(raw(post(MY_POSTS + "/" + id + NO_SUCH_ROUTE), c.yamada, e.getValue()));
                if (old.status() != 404 || !"COMMON_005".equals(old.code())) {
                    mismatches.add(e.getKey() + ": 404 COMMON_005 でない " + old);
                }
                if ("COMMON_001".equals(old.code()) || old.fieldNames().contains("shareTargetExactlyOne")) {
                    mismatches.add(e.getKey() + ": 旧 DTO の検証が残っている " + old);
                }
                if (!old.equals(none)) {
                    mismatches.add(e.getKey() + ": 存在しない経路と異なる 旧=" + old + " 比較=" + none);
                }
            }
            assertThat(mismatches).isEmpty();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-60a-6: 他テナントの管理者・組織の記事
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-60a-6 他テナントの管理者")
    class OtherTenant {

        @Test
        @DisplayName("AC-60a-6: 野球部の部長が、サッカー部・協会の直接記事・山田さんの個人記事・存在しない ID で旧 POST（所属外の teamId=サッカー部・organizationId=協会）・旧 DELETE を叩いても、同じメソッドの存在しない経路と同じ応答")
        void 他テナントの管理者も存在しない経路と同じ() throws Exception {
            assertThat(baseballAssociation).as("野球協会").isNotNull();
            Map<String, Long> posts = postsOf(
                    "サッカー部の直接記事", soccerPost, "協会の直接記事", associationPost,
                    "山田さんの個人記事", yamadaPost, "存在しない ID", MISSING_POST_ID);
            List<String> bodies = List.of(json(Map.of("teamId", c.soccer)), json(Map.of("organizationId", c.association)));

            List<String> mismatches = new ArrayList<>();
            for (Map.Entry<String, Long> post : posts.entrySet()) {
                String id = String.valueOf(post.getValue());
                for (String body : bodies) {
                    compare(mismatches, post.getKey() + " 旧 POST " + body, oldPost(c.outsider, id, body),
                            noSuchPost(c.outsider, id, body));
                }
                for (String shareId : SHARE_IDS) {
                    compare(mismatches, post.getKey() + " 旧 DELETE shareId=" + shareId,
                            oldDelete(c.outsider, id, shareId), noSuchDelete(c.outsider, id, shareId));
                }
            }
            assertThat(mismatches).as("存在しない経路と区別できる組").isEmpty();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-60a-7: ID の境界
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-60a-7 ID の境界")
    class Boundaries {

        @Test
        @DisplayName("AC-60a-7: 記事 ID・shareId に 0・-1・Long の最大・最大＋1・abc を入れても、どれも 404 COMMON_005 で存在しない経路と同じ。型変換に由来する 400 は返らない")
        void 境界のIDでも404() throws Exception {
            String body = json(Map.of("teamId", c.soccer));
            String own = String.valueOf(yamadaPost);
            List<String> mismatches = new ArrayList<>();
            for (String boundary : BOUNDARY_IDS) {
                check404(mismatches, "旧 POST 記事 ID=" + boundary, oldPost(c.yamada, boundary, body),
                        noSuchPost(c.yamada, boundary, body));
                check404(mismatches, "旧 DELETE 記事 ID=" + boundary, oldDelete(c.yamada, boundary, "1"),
                        noSuchDelete(c.yamada, boundary, "1"));
                check404(mismatches, "旧 DELETE shareId=" + boundary, oldDelete(c.yamada, own, boundary),
                        noSuchDelete(c.yamada, own, boundary));
            }
            assertThat(mismatches).isEmpty();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 補助
    // ═════════════════════════════════════════════════════════════════════

    /** 比べる応答の中身。 */
    record Response(int status, String code, String message, boolean hasFieldErrors, List<String> fieldNames) {

        static Response of(MvcResult result) throws Exception {
            String body = result.getResponse().getContentAsString();
            JsonNode error = body.isBlank() ? null : MAPPER.readTree(body).path("error");
            List<String> fields = new ArrayList<>();
            if (error != null && error.path("fieldErrors").isArray()) {
                error.path("fieldErrors").forEach(f -> fields.add(f.path("field").asText()));
            }
            return new Response(result.getResponse().getStatus(),
                    error == null ? null : error.path("code").asText(null),
                    error == null ? null : error.path("message").asText(null),
                    !fields.isEmpty(), fields);
        }
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    record Body(MediaType type, String content) {
    }

    private void compare(List<String> mismatches, String label, MvcResult old, MvcResult none) throws Exception {
        Response o = Response.of(old);
        Response n = Response.of(none);
        if (!o.equals(n)) {
            mismatches.add(label + ": 旧=" + o + " 比較=" + n);
        }
    }

    private void check404(List<String> mismatches, String label, MvcResult old, MvcResult none) throws Exception {
        Response o = Response.of(old);
        if (o.status() != 404 || !"COMMON_005".equals(o.code())) {
            mismatches.add(label + ": 404 COMMON_005 でない " + o);
        }
        compare(mismatches, label, old, none);
    }

    private static Map<String, Long> postsOf(Object... labelAndId) {
        Map<String, Long> posts = new LinkedHashMap<>();
        for (int i = 0; i < labelAndId.length; i += 2) {
            posts.put((String) labelAndId[i], (Long) labelAndId[i + 1]);
        }
        return posts;
    }

    private String json(Object body) throws Exception {
        return objectMapper.writeValueAsString(body);
    }

    private MvcResult oldPost(Long viewer, String postId, String body) throws Exception {
        return raw(post(MY_POSTS + "/" + postId + OLD_SHARE), viewer, new Body(MediaType.APPLICATION_JSON, body));
    }

    private MvcResult noSuchPost(Long viewer, String postId, String body) throws Exception {
        return raw(post(MY_POSTS + "/" + postId + NO_SUCH_ROUTE), viewer, new Body(MediaType.APPLICATION_JSON, body));
    }

    private MvcResult oldDelete(Long viewer, String postId, String shareId) throws Exception {
        return raw(delete(MY_POSTS + "/" + postId + OLD_SHARES + shareId), viewer, new Body(null, null));
    }

    private MvcResult noSuchDelete(Long viewer, String postId, String x) throws Exception {
        return raw(delete(MY_POSTS + "/" + postId + NO_SUCH_ROUTE + "/" + x), viewer, new Body(null, null));
    }

    /** viewer が null なら未認証。本文は型・中身をそのまま送る（JSON に直さない）。 */
    private MvcResult raw(MockHttpServletRequestBuilder request, Long viewer, Body body) throws Exception {
        if (body.type() != null) {
            request.contentType(body.type());
        }
        if (body.content() != null) {
            request.content(body.content());
        }
        if (viewer != null) {
            request.with(user(viewer.toString()));
        }
        return mockMvc.perform(request).andReturn();
    }
}
