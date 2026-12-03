package com.mannschaft.app.cms;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261202-1739 AC-8: 同じ version を持つ2つの PUT を並行に投げると、片方は 200、もう片方は 409（CMS_009）になり、
 * 最終的な DB の内容は 200 側になる（試練）。
 *
 * <p>テスト全体のトランザクションは置かず、実 HTTP フィルタ経由で2スレッドを CountDownLatch で同時に開始する。
 * どちらの交錯順（後発が version 照合で弾かれる／flush 時の楽観ロック失敗）でも結果は「200 が1件・409 が1件」になる。
 * 行は確定するので、メール・slug・スコープはテストごとに一意にする。</p>
 */
@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261202-1739 ブログ記事の楽観ロック（並行 PUT・実 DB）")
class BlogPostOptimisticLockConcurrencyIT extends AbstractMySqlIntegrationTest {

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

    @RepeatedTest(5)
    @DisplayName("AC-8: 同じ version の並行 PUT は 200 と 409 が1件ずつで、DB は 200 側の内容になる")
    void ac8_並行PUTは片方だけ成功する() throws Exception {
        String key = UUID.randomUUID().toString().substring(0, 8);
        long[] ids = transactionTemplate.execute(status -> {
            Long teamId = TeamOrgFixtureHelper.insertTeam(em, "並行チーム", "blog-ol-cc-" + key);
            UserEntity author = UserEntity.builder().email("blog-ol-cc-" + key + "@example.com")
                    .lastName("試練").firstName("author").displayName("並行 author").isSearchable(true)
                    .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
            em.persist(author);
            MembershipTestHelper.insertMembership(em, author.getId(), ScopeType.TEAM, teamId, RoleKind.MEMBER);
            BlogPostEntity post = BlogPostEntity.builder()
                    .teamId(teamId).authorId(author.getId())
                    .title("元題").slug("cc-" + key).body("元本文")
                    .postType(PostType.BLOG).visibility(Visibility.MEMBERS_ONLY).status(PostStatus.DRAFT)
                    .readingTimeMinutes((short) 1).build();
            em.persist(post);
            em.flush();
            return new long[]{post.getId(), author.getId(), post.getVersion()};
        });
        long postId = ids[0];
        long authorId = ids[1];
        int version = (int) ids[2];

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<MvcResult>> futures = new ArrayList<>();
            for (String label : List.of("A", "B")) {
                Callable<MvcResult> call = () -> {
                    ready.countDown();
                    go.await();
                    return mockMvc.perform(put("/api/v1/blog/posts/{id}", postId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    Map.of("title", "題" + label, "body", "本文" + label, "version", version)))
                            .with(user(String.valueOf(authorId)))).andReturn();
                };
                futures.add(pool.submit(call));
            }
            assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
            go.countDown();

            int ok = 0;
            int conflict = 0;
            for (Future<MvcResult> future : futures) {
                MvcResult result = future.get(60, TimeUnit.SECONDS);
                int status = result.getResponse().getStatus();
                if (status == 200) {
                    ok++;
                } else if (status == 409) {
                    conflict++;
                    assertThat(objectMapper.readTree(result.getResponse().getContentAsString())
                            .path("error").path("code").asText()).isEqualTo("CMS_009");
                }
            }
            assertThat(ok).as("200 の件数").isEqualTo(1);
            assertThat(conflict).as("409 の件数").isEqualTo(1);

            Map<String, Object> row = jdbcTemplate.queryForMap(
                    "SELECT title, body, version FROM blog_posts WHERE id = ?", postId);
            String title = (String) row.get("title");
            assertThat(title).isIn("題A", "題B");
            assertThat(row.get("body")).isEqualTo("本文" + title.substring(1));
            assertThat(((Number) row.get("version")).intValue()).isEqualTo(version + 1);
        } finally {
            pool.shutdownNow();
        }
    }
}
