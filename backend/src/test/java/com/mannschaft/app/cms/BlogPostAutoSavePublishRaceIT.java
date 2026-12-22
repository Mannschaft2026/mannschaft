package com.mannschaft.app.cms;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

/**
 * CMP-261206-0729 自動保存の読みと flush の間に公開が確定する競合（実 DB・2スレッド）。
 *
 * <p>自動保存は記事を FOR UPDATE なしで読み、状態の確認（CMS_030）は読んだ時点の状態で行う。読んでから flush までの間に
 * 他の取引が記事を公開しても、公開は version を進めるので、自動保存の UPDATE は楽観ロックの失敗（409 CMS_009）に写り、
 * 公開版の題名・本文は書き換わらない。T1 が {@code findForPublicationUpdate} で行を握って PUBLISHED にし（未コミット）、
 * T2 の自動保存（古い version＝読んだ時点では一致）が行ロック待ちに入ったのを確かめてから T1 をコミットする。
 * テスト全体のトランザクションは置かず、確定した行は {@link #cleanUp()} で削除する。</p>
 */
@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261206-0729 自動保存と公開の競合（実 DB）")
class BlogPostAutoSavePublishRaceIT extends AbstractMySqlIntegrationTest {

    private static final LocalDateTime BASE_TIME = LocalDateTime.of(2026, 12, 6, 10, 0);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private BlogPostRepository postRepository;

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

    @Test
    @DisplayName("読んだ時点で DRAFT・version 一致の自動保存も、flush 前に公開が確定すれば 409 CMS_009 で、公開版は変わらない")
    void 自動保存のflush前に公開が確定すればCMS_009() throws Exception {
        int version = fixtureDraft();
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // T1: 行を FOR UPDATE で握って公開し（version +1）、合図までコミットしない
            Future<?> publisher = pool.submit(() -> transactionTemplate.executeWithoutResult(status -> {
                BlogPostEntity entity = postRepository.findForPublicationUpdate(postId).orElseThrow();
                entity.publish(null, BASE_TIME);
                postRepository.saveAndFlush(entity);
                locked.countDown();
                try {
                    assertThat(commit.await(60, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }));
            assertThat(locked.await(30, TimeUnit.SECONDS)).as("T1 が行を握った").isTrue();

            // T2: 読んだ時点では DRAFT・version 一致（T1 は未コミット）。UPDATE で T1 の行ロックを待つ
            Future<MvcResult> autoSave = pool.submit(() -> mockMvc.perform(
                    patch("/api/v1/blog/posts/{id}/auto-save", postId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    Map.of("title", "書きかけの題名", "body", "書きかけの本文", "version", version)))
                            .with(user(String.valueOf(userId)))).andReturn());
            assertThat(awaitLockWait()).as("T2 の自動保存が行ロック待ちに入った").isTrue();

            commit.countDown();
            publisher.get(60, TimeUnit.SECONDS);
            MvcResult result = autoSave.get(60, TimeUnit.SECONDS);

            assertThat(result.getResponse().getStatus()).isEqualTo(409);
            assertThat(objectMapper.readTree(result.getResponse().getContentAsString())
                    .path("error").path("code").asText()).isEqualTo("CMS_009");
        } finally {
            commit.countDown();
            pool.shutdownNow();
        }

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT title, body, status, version FROM blog_posts WHERE id = ?", postId);
        assertThat(row.get("title")).isEqualTo("公開版タイトル");
        assertThat(row.get("body")).isEqualTo("公開版本文");
        assertThat(row.get("status")).isEqualTo("PUBLISHED");
        assertThat(((Number) row.get("version")).intValue()).isEqualTo(version + 1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM blog_post_revisions WHERE blog_post_id = ?", Long.class, postId)).isZero();
    }

    /** InnoDB でロック待ちの取引が現れるまで待つ（最大 20 秒）。 */
    private boolean awaitLockWait() throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            Long waiting = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.INNODB_TRX WHERE trx_state = 'LOCK WAIT'", Long.class);
            if (waiting != null && waiting > 0) {
                return true;
            }
            TimeUnit.MILLISECONDS.sleep(100);
        }
        return false;
    }

    /** 下書きの記事を確定させ、現在の version を返す。 */
    private int fixtureDraft() {
        String key = UUID.randomUUID().toString().substring(0, 8);
        return transactionTemplate.execute(status -> {
            teamId = TeamOrgFixtureHelper.insertTeam(em, "自動保存競合チーム", "blog-asr-" + key);
            UserEntity author = UserEntity.builder().email("blog-asr-" + key + "@example.com")
                    .lastName("試練").firstName("author").displayName("自動保存競合 author").isSearchable(true)
                    .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
            em.persist(author);
            userId = author.getId();
            MembershipTestHelper.insertMembership(em, userId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            // CMP-261207-0832: チーム記事を書けるのはスコープ管理者だけ（作者本人でも MEMBER は 403）なので、編集者はチーム ADMIN
            MembershipTestHelper.insertUserRole(em, userId, "ADMIN", teamId, null);
            BlogPostEntity post = BlogPostEntity.builder()
                    .teamId(teamId).authorId(userId)
                    .title("公開版タイトル").slug("asr-" + key).body("公開版本文")
                    .postType(PostType.BLOG).visibility(Visibility.MEMBERS_ONLY).status(PostStatus.DRAFT)
                    .readingTimeMinutes((short) 1).build();
            em.persist(post);
            em.flush();
            postId = post.getId();
            return post.getVersion();
        });
    }
}
