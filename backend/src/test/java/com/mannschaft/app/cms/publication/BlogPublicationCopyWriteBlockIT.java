package com.mannschaft.app.cms.publication;

import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostRevisionEntity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261207-0834 写しの書込封鎖（試練）。軍議 AC の G（AC-44・46a・46b・47）。
 *
 * <p>テストのトランザクション内では牧場の native 経路は動かない（呼出し側にトランザクションがあると素通し）。
 * native 経路の封鎖（AC-45）はトランザクションを持たない {@code BlogPublicationCopyNativeBlockIT}。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261207-0834 写しの書込封鎖（試練）")
class BlogPublicationCopyWriteBlockIT extends BlogPublicationItSupport {

    @Override
    protected boolean requiresCommittedSoccerTeam() {
        return true;
    }


    private static final String POSTS = "/api/v1/blog/posts";

    /** 写しへの書込経路（AC-44 の 9 経路）。 */
    private Map<String, Function<Long, MockHttpServletRequestBuilder>> writeRoutes(Long revisionId) {
        Map<String, Function<Long, MockHttpServletRequestBuilder>> routes = new LinkedHashMap<>();
        routes.put("PUT", id -> put(POSTS + "/{id}", id));
        routes.put("auto-save", id -> patch(POSTS + "/{id}/auto-save", id));
        routes.put("publish", id -> patch(POSTS + "/{id}/publish", id));
        routes.put("restore", id -> post(POSTS + "/{id}/revisions/{rid}/restore", id, revisionId));
        routes.put("duplicate", id -> post(POSTS + "/{id}/duplicate", id));
        routes.put("preview-token", id -> post(POSTS + "/{id}/preview-token", id));
        routes.put("public-visible", id -> patch(POSTS + "/{id}/public-visible", id));
        routes.put("DELETE", id -> delete(POSTS + "/{id}", id));
        routes.put("upload-url", id -> post("/api/v1/blog/media/upload-url"));
        return routes;
    }

    private Object bodyFor(String route, long copyId, int version) {
        return switch (route) {
            case "PUT" -> Map.of("title", "書換え", "body", "書換えの本文", "version", version);
            case "auto-save" -> Map.of("title", "自動保存", "body", "自動保存の本文", "version", version);
            case "publish" -> Map.of("status", "ARCHIVED");
            case "public-visible" -> Map.of("publicVisible", false);
            case "upload-url" -> Map.of("media_type", "IMAGE", "content_type", "image/png", "file_size", 1024,
                    "scope_type", "TEAM", "scope_id", c.soccer, "blog_post_id", copyId);
            default -> null;
        };
    }

    private long revisionOf(long copyId) {
        return inTx(() -> {
            BlogPostRevisionEntity rev = BlogPostRevisionEntity.builder().blogPostId(copyId).revisionNumber(1)
                    .title("旧版").body("旧版の本文").editorId(c.yamada).build();
            em.persist(rev);
            em.flush();
            return rev.getId();
        });
    }

    @Test
    @DisplayName("AC-44: 部長・副部長A が写しに 9 経路（PUT・auto-save・publish・restore・duplicate・preview-token・public-visible・DELETE・upload-url）で書き込むと、すべて 409 CMS_008 で写しは変わらない（version 含む）")
    void ac44_写しへの書込は409() throws Exception {
        for (Long viewer : List.of(c.bucho, c.deputyA)) {
            Copy copy = publishedTeamCopy(personalPost(c.yamada), Visibility.MEMBERS_ONLY);
            long revision = revisionOf(copy.copyId());
            flush();
            Map<String, Object> before = postRow(copy.copyId());
            int version = ((Number) before.get("version")).intValue();
            for (var route : writeRoutes(revision).entrySet()) {
                MvcResult result = send(route.getValue().apply(copy.copyId()), viewer,
                        bodyFor(route.getKey(), copy.copyId(), version));
                assertThat(outcome(result)).as("viewer=%d %s", viewer, route.getKey()).isEqualTo("409 CMS_008");
                flush();
                assertThat(postRow(copy.copyId())).as("viewer=%d %s 写しは不変", viewer, route.getKey())
                        .isEqualTo(before);
            }
        }
    }

    @Nested
    @DisplayName("AC-46a: bulk（ARCHIVE・DELETE・PUBLISH）")
    class Bulk {

        private MvcResult bulk(Long viewer, String action, List<Long> ids) throws Exception {
            return send(patch(POSTS + "/bulk"), viewer, Map.of("action", action, "ids", ids));
        }

        @Test
        @DisplayName("AC-46a: 部長が写しを含めて送ると 409 CMS_008 で全体ロールバック。通常記事の後に写しを指定しても先の通常記事の変更は残らない")
        void ac46a_部長は409() throws Exception {
            for (String action : List.of("ARCHIVE", "DELETE", "PUBLISH")) {
                Copy copy = publishedTeamCopy(personalPost(c.yamada), Visibility.MEMBERS_ONLY);
                long normal = scopePost(c.soccer, null, c.bucho,
                        "PUBLISH".equals(action) ? PostStatus.DRAFT : PostStatus.PUBLISHED,
                        Visibility.MEMBERS_ONLY, LocalDateTime.now().minusDays(1));
                flush();
                Map<String, Object> normalBefore = postRow(normal);
                Map<String, Object> copyBefore = postRow(copy.copyId());
                assertThat(outcome(bulk(c.bucho, action, List.of(normal, copy.copyId())))).as(action)
                        .isEqualTo("409 CMS_008");
                flush();
                assertThat(postRow(normal)).as(action + " 通常記事").isEqualTo(normalBefore);
                assertThat(postRow(copy.copyId())).as(action + " 写し").isEqualTo(copyBefore);
            }
        }

        @Test
        @DisplayName("AC-46a: 副部長B（閲覧できる・書込できない）が写しを含めて送ると 403 COMMON_002")
        void ac46a_副部長Bは403() throws Exception {
            Copy copy = publishedTeamCopy(personalPost(c.yamada), Visibility.MEMBERS_ONLY);
            for (String action : List.of("ARCHIVE", "DELETE", "PUBLISH")) {
                assertThat(outcome(bulk(c.deputyB, action, List.of(copy.copyId())))).as(action)
                        .isEqualTo("403 COMMON_002");
            }
            assertThat(postRow(copy.copyId()).get("deleted_at")).isNull();
        }

        @Test
        @DisplayName("AC-46a: 部外者（閲覧できない）が写しを含めて送ると 200 で、写しは不存在 ID と同じく skippedIds に入る")
        void ac46a_部外者はskipped() throws Exception {
            Copy copy = publishedTeamCopy(personalPost(c.yamada), Visibility.MEMBERS_ONLY);
            for (String action : List.of("ARCHIVE", "DELETE", "PUBLISH")) {
                MvcResult result = bulk(c.outsider, action, List.of(copy.copyId(), MISSING_ID));
                assertThat(outcome(result)).as(action).isEqualTo("200");
                assertThat(data(result).path("skippedIds").toString()).as(action)
                        .contains(String.valueOf(copy.copyId())).contains(String.valueOf(MISSING_ID));
            }
            assertThat(postRow(copy.copyId()).get("deleted_at")).isNull();
        }
    }

    @Test
    @DisplayName("AC-46b: 書込できない者（副部長B・部外者）は単体経路でも、同じ visibility のサッカー部の直接記事と同じ応答（既存の書込の門）になり CMS_008 を返さない。個人経路（PUT・DELETE・publish・self-review）でも同じ")
    void ac46b_書込できない者は既存の門() throws Exception {
        Copy copy = publishedTeamCopy(personalPost(c.yamada), Visibility.MEMBERS_ONLY);
        long direct = scopePost(c.soccer, null, c.bucho, PostStatus.PUBLISHED, Visibility.MEMBERS_ONLY,
                LocalDateTime.now().minusDays(1));
        long copyRevision = revisionOf(copy.copyId());
        long directRevision = revisionOf(direct);
        Map<String, Function<Long, MockHttpServletRequestBuilder>> copyRoutes = writeRoutes(copyRevision);
        Map<String, Function<Long, MockHttpServletRequestBuilder>> directRoutes = writeRoutes(directRevision);
        for (String route : copyRoutes.keySet()) {
            for (Long viewer : List.of(c.deputyB, c.outsider)) {
                String onCopy = outcome(send(copyRoutes.get(route).apply(copy.copyId()), viewer,
                        bodyFor(route, copy.copyId(), 1)));
                String onDirect = outcome(send(directRoutes.get(route).apply(direct), viewer,
                        bodyFor(route, direct, 1)));
                assertThat(onCopy).as("%s viewer=%d", route, viewer).isEqualTo(onDirect).doesNotContain("CMS_008");
            }
        }
        Map<String, Function<Long, MockHttpServletRequestBuilder>> personal = new LinkedHashMap<>();
        personal.put("PUT", id -> put(MY_POSTS + "/{id}", id));
        personal.put("DELETE", id -> delete(MY_POSTS + "/{id}", id));
        personal.put("publish", id -> patch(MY_POSTS + "/{id}/publish", id));
        personal.put("self-review", id -> patch(MY_POSTS + "/{id}/self-review", id));
        for (var route : personal.entrySet()) {
            Object body = switch (route.getKey()) {
                case "PUT" -> Map.of("title", "書換え", "body", "本文", "version", 1);
                case "publish" -> Map.of("status", "ARCHIVED");
                case "self-review" -> Map.of("action", "DELETE");
                default -> null;
            };
            for (Long viewer : List.of(c.yamada, c.deputyB, c.outsider)) {
                String onCopy = outcome(send(route.getValue().apply(copy.copyId()), viewer, body));
                String onDirect = outcome(send(route.getValue().apply(direct), viewer, body));
                assertThat(onCopy).as("個人経路 %s viewer=%d", route.getKey(), viewer).isEqualTo(onDirect)
                        .doesNotContain("CMS_008");
            }
        }
        assertThat(postRow(copy.copyId()).get("deleted_at")).isNull();
    }

    @Test
    @DisplayName("AC-47: 写しへのリアクションと部長によるお知らせ（BLOG_POST）登録は従来どおりできる")
    void ac47_リアクションとお知らせ() throws Exception {
        Copy copy = publishedTeamCopy(personalPost(c.yamada), Visibility.MEMBERS_ONLY);
        assertThat(outcome(send(post(POSTS + "/{postId}/reactions", copy.copyId()), c.sato, null))).startsWith("20");
        assertThat(outcome(send(post("/api/v1/teams/{teamId}/announcements", c.soccer), c.bucho,
                Map.of("sourceType", "BLOG_POST", "sourceId", copy.copyId())))).isEqualTo("201");
        // 封鎖が閲覧を巻き込まない
        assertThat(outcome(send(get(POSTS + "/{slug}", postRow(copy.copyId()).get("slug"))
                .param("teamId", c.soccer.toString()), c.sato, null))).isEqualTo("200");
    }
}
