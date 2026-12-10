package com.mannschaft.app.cms;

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
import org.junit.jupiter.api.AfterEach;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261205-0530 リビジョン上限に達した公開記事への、同じ version の並行 PUT（実 DB・2スレッド）。
 *
 * <p>PUT が記事を FOR UPDATE で最初に読むため、同一記事の保存は直列化される。敗者は待機後に最新の version を読んで
 * 409 CMS_009 になり、一意制約 {@code uq_bpr_post_revision} 違反（500）にならない。
 * テスト全体のトランザクションは置かず、確定した行は {@link #cleanUp()} で削除する。</p>
 */
@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261205-0530 ブログリビジョンの採番（並行 PUT・実 DB）")
class BlogPostRevisionConcurrencyIT extends AbstractMySqlIntegrationTest {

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

    private Long teamId;
    private Long userId;
    private Long postId;

    @AfterEach
    void cleanUp() {
        if (postId != null) {
            jdbcTemplate.update("DELETE FROM blog_post_revisions WHERE blog_post_id = ?", postId);
            jdbcTemplate.update("DELETE FROM blog_posts WHERE id = ?", postId);
        }
        if (userId != null) {
            jdbcTemplate.update("DELETE FROM memberships WHERE user_id = ?", userId);
            jdbcTemplate.update("DELETE FROM user_roles WHERE user_id = ?", userId);
        }
        if (teamId != null) {
            jdbcTemplate.update("DELETE FROM teams WHERE id = ?", teamId);
        }
        if (userId != null) {
            jdbcTemplate.update("DELETE FROM users WHERE id = ?", userId);
        }
    }

    @RepeatedTest(5)
    @DisplayName("上限(10版)到達済みの公開記事への同じ version の並行 PUT は 200 と 409 が1件ずつで、番号は重複せず11が1件だけ増える")
    void 並行PUTは片方だけ成功し番号は衝突しない() throws Exception {
        int version = fixtureWithFullRevisions();

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<MvcResult>> futures = new ArrayList<>();
            for (String label : List.of("A", "B")) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return mockMvc.perform(put("/api/v1/blog/posts/{id}", postId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    Map.of("title", "題" + label, "body", "本文" + label, "version", version)))
                            .with(user(String.valueOf(userId)))).andReturn();
                }));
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
                } else {
                    throw new AssertionError("想定外のステータス " + status + ": " + result.getResponse().getContentAsString());
                }
            }
            assertThat(ok).as("200 の件数").isEqualTo(1);
            assertThat(conflict).as("409 の件数").isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }

        List<Integer> numbers = jdbcTemplate.queryForList(
                "SELECT revision_number FROM blog_post_revisions WHERE blog_post_id = ? ORDER BY revision_number",
                Integer.class, postId);
        // 既存 10版(1..10) + 勝者の1版(11) を保存し、上限10に刈り込まれて 2..11。敗者の版は残らない。
        assertThat(numbers).containsExactly(2, 3, 4, 5, 6, 7, 8, 9, 10, 11);
    }

    /** 公開記事と、上限ちょうど（番号 1..10）のリビジョンを確定させ、記事の現在の version を返す。 */
    private int fixtureWithFullRevisions() {
        String key = UUID.randomUUID().toString().substring(0, 8);
        return transactionTemplate.execute(status -> {
            teamId = TeamOrgFixtureHelper.insertTeam(em, "採番並行チーム", "blog-rc-" + key);
            UserEntity author = UserEntity.builder().email("blog-rc-" + key + "@example.com")
                    .lastName("試練").firstName("author").displayName("採番並行 author").isSearchable(true)
                    .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
            em.persist(author);
            userId = author.getId();
            MembershipTestHelper.insertMembership(em, userId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            // CMP-261207-0832: チーム・組織の記事を書けるのはスコープ管理者だけ。作者をスコープの ADMIN にする
            MembershipTestHelper.insertUserRole(em, userId, "ADMIN", teamId, null);
            BlogPostEntity post = BlogPostEntity.builder()
                    .teamId(teamId).authorId(userId)
                    .title("元題").slug("rc-" + key).body("元本文")
                    .postType(PostType.BLOG).visibility(Visibility.MEMBERS_ONLY).status(PostStatus.PUBLISHED)
                    .readingTimeMinutes((short) 1).build();
            em.persist(post);
            em.flush();
            postId = post.getId();
            for (int n = 1; n <= 10; n++) {
                em.persist(BlogPostRevisionEntity.builder()
                        .blogPostId(postId).revisionNumber(n).title("t" + n).body("b" + n).build());
            }
            em.flush();
            return post.getVersion();
        });
    }
}
