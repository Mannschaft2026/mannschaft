package com.mannschaft.app.cms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261208-0559 ブログ本文の入力上限（50000 字）まで、和文でも保存できる（試練）。
 *
 * <p>本文の入力上限は 50000 字（{@code @Size(max = 50000)}）だが、{@code blog_posts.body}・{@code blog_post_revisions.body}
 * が TEXT（65535 バイト）だったため、和文（UTF-8 で 3 バイト/字）は 21846 字を超えると作成・PUT・自動保存・リビジョン保存が
 * Data truncation で 500 になっていた。列を MEDIUMTEXT に広げ、上限ちょうどの 50000 字の和文が保存でき、50001 字は従来どおり
 * 400 になることを固定する。</p>
 *
 * <p>応答の 500 は要求の取引の確定（flush/commit）で起きるため、テスト全体のトランザクションは置かず、要求ごとに確定させる。
 * 確定した行は {@link #cleanUp()} で削除する。</p>
 */
@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261208-0559 和文 50000 字のブログ本文（実 DB）")
class BlogPostLargeBodyIT extends AbstractMySqlIntegrationTest {

    private static final String POSTS = "/api/v1/blog/posts";
    private static final int MAX_BODY = 50_000;
    /** TEXT（65535 バイト）に収まらない最小の和文の字数（3 バイト × 21846 = 65538 バイト）。 */
    private static final int OVER_TEXT = 21_846;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @PersistenceContext
    private EntityManager em;

    private String key;
    private Long userId;

    @BeforeEach
    void setUp() {
        key = UUID.randomUUID().toString().substring(0, 8);
        userId = transactionTemplate.execute(status -> {
            UserEntity author = UserEntity.builder().email("blog-lb-" + key + "@example.com")
                    .lastName("試練").firstName("author").displayName("長文 author").isSearchable(true)
                    .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
            em.persist(author);
            return author.getId();
        });
    }

    @AfterEach
    void cleanUp() {
        if (userId == null) {
            return;
        }
        List<Long> postIds = jdbcTemplate.queryForList(
                "SELECT id FROM blog_posts WHERE author_id = ?", Long.class, userId);
        for (Long postId : postIds) {
            jdbcTemplate.update("DELETE FROM blog_post_revisions WHERE blog_post_id = ?", postId);
            jdbcTemplate.update("DELETE FROM blog_posts WHERE id = ?", postId);
        }
        jdbcTemplate.update("DELETE FROM users WHERE id = ?", userId);
    }

    @Test
    @DisplayName("作成（POST）: 和文 50000 字・21846 字は 201 で全文が保存され、50001 字は 400")
    void 作成() throws Exception {
        for (int length : List.of(OVER_TEXT, MAX_BODY)) {
            MvcResult created = create(japanese(length));
            assertThat(created.getResponse().getStatus()).as("和文 %d 字の作成", length).isEqualTo(201);
            long postId = idOf(created);
            assertThat(bodyLength("blog_posts", "id", postId)).as("保存された字数").isEqualTo(length);
        }

        MvcResult tooLong = create(japanese(MAX_BODY + 1));
        assertThat(tooLong.getResponse().getStatus()).as("和文 50001 字の作成").isEqualTo(400);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM blog_posts WHERE author_id = ?", Long.class, userId)).isEqualTo(2L);
    }

    @Test
    @DisplayName("自動保存（PATCH auto-save）: 下書きへ和文 50000 字は 200 で全文が保存され、50001 字は 400 で本文は変わらない")
    void 自動保存() throws Exception {
        long postId = newPost(PostStatus.DRAFT);

        MvcResult saved = autoSave(postId, japanese(MAX_BODY), versionInDb(postId));
        assertThat(saved.getResponse().getStatus()).isEqualTo(200);
        assertThat(bodyLength("blog_posts", "id", postId)).isEqualTo(MAX_BODY);

        MvcResult tooLong = autoSave(postId, japanese(MAX_BODY + 1), versionInDb(postId));
        assertThat(tooLong.getResponse().getStatus()).isEqualTo(400);
        assertThat(bodyLength("blog_posts", "id", postId)).isEqualTo(MAX_BODY);
    }

    @Test
    @DisplayName("更新（PUT）とリビジョン保存: 公開記事へ和文 50000 字の PUT は 200、続く PUT で 50000 字の公開版がリビジョンに残り、50001 字は 400")
    void 更新とリビジョン() throws Exception {
        long postId = newPost(PostStatus.PUBLISHED);
        String large = japanese(MAX_BODY);

        MvcResult first = update(postId, large, versionInDb(postId));
        assertThat(first.getResponse().getStatus()).as("50000 字の PUT").isEqualTo(200);
        assertThat(bodyLength("blog_posts", "id", postId)).isEqualTo(MAX_BODY);

        // 公開記事の再編集は、編集前の公開版（和文 50000 字）をリビジョンに保存する
        MvcResult second = update(postId, "短い本文", versionInDb(postId));
        assertThat(second.getResponse().getStatus()).as("50000 字の公開版をリビジョンへ残す PUT").isEqualTo(200);
        Integer revisionLength = jdbcTemplate.queryForObject(
                "SELECT MAX(CHAR_LENGTH(body)) FROM blog_post_revisions WHERE blog_post_id = ?", Integer.class, postId);
        assertThat(revisionLength).isEqualTo(MAX_BODY);

        MvcResult tooLong = update(postId, japanese(MAX_BODY + 1), versionInDb(postId));
        assertThat(tooLong.getResponse().getStatus()).as("50001 字の PUT").isEqualTo(400);
        assertThat(bodyLength("blog_posts", "id", postId)).isEqualTo("短い本文".length());
    }

    // ═════════════════════════════════════════════════════════════════════
    // 要求
    // ═════════════════════════════════════════════════════════════════════

    private MvcResult create(String body) throws Exception {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("title", "長文の記事 " + key);
        request.put("body", body);
        return mockMvc.perform(json(post(POSTS), request).with(user(userId.toString()))).andReturn();
    }

    private MvcResult autoSave(long postId, String body, int version) throws Exception {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("title", "長文の下書き");
        request.put("body", body);
        request.put("version", version);
        return mockMvc.perform(json(patch(POSTS + "/{id}/auto-save", postId), request)
                .with(user(userId.toString()))).andReturn();
    }

    private MvcResult update(long postId, String body, int version) throws Exception {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("title", "長文の公開記事");
        request.put("body", body);
        request.put("version", version);
        return mockMvc.perform(json(put(POSTS + "/{id}", postId), request)
                .with(user(userId.toString()))).andReturn();
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder builder, Map<String, ?> body)
            throws Exception {
        return builder.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
    }

    private long idOf(MvcResult result) throws Exception {
        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
        return data.path("id").asLong();
    }

    // ═════════════════════════════════════════════════════════════════════
    // DB
    // ═════════════════════════════════════════════════════════════════════

    /** 和文（UTF-8 で 3 バイト/字）の本文。 */
    private static String japanese(int length) {
        return "あ".repeat(length);
    }

    private long newPost(PostStatus status) {
        String slug = "lb-" + key + "-" + status.name().toLowerCase();
        return transactionTemplate.execute(tx -> {
            BlogPostEntity post = BlogPostEntity.builder()
                    .userId(userId).authorId(userId)
                    .title("元の題名").slug(slug).body("元の本文")
                    .postType(PostType.BLOG).visibility(Visibility.PRIVATE).status(status)
                    .readingTimeMinutes((short) 1).build();
            em.persist(post);
            em.flush();
            return post.getId();
        });
    }

    private int versionInDb(long postId) {
        return jdbcTemplate.queryForObject("SELECT version FROM blog_posts WHERE id = ?", Integer.class, postId);
    }

    private int bodyLength(String table, String idColumn, long id) {
        return jdbcTemplate.queryForObject(
                "SELECT CHAR_LENGTH(body) FROM " + table + " WHERE " + idColumn + " = ?", Integer.class, id);
    }
}
