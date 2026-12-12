package com.mannschaft.app.cms;

import com.mannschaft.app.cms.dto.SharePostRequest;
import com.mannschaft.app.cms.dto.SharePostResponse;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.entity.BlogPostRevisionEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.cms.repository.BlogPostRevisionRepository;
import com.mannschaft.app.cms.service.BlogPostService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link BlogPostService}（クラス既定は readOnly 取引）から書込サービスへ委譲する各操作が、
 * 実 DB で「Connection is read-only」にならず書き込めることを固定する。
 *
 * <p>委譲先の {@code @Transactional} は REQUIRED で外側の readOnly 取引に参加するため、ファサード側に
 * {@code @Transactional} が無いと書込時に 500 になる（実機で restoreRevision・sharePost を確認）。
 * モックの単体テストでは取引の readOnly を再現できないので、テスト全体の取引を置かず実 DB で呼ぶ。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("BlogPostService の書込委譲は readOnly 取引で失敗しない（実 DB）")
class BlogPostDelegatedWriteTxIT extends AbstractMySqlIntegrationTest {

    @PersistenceContext
    private EntityManager em;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private BlogPostService blogPostService;
    @Autowired
    private BlogPostRepository blogPostRepository;
    @Autowired
    private BlogPostRevisionRepository revisionRepository;

    private String key;
    private Long userId;
    private Long postId;

    @BeforeEach
    void setUp() {
        key = UUID.randomUUID().toString().substring(0, 8);
        userId = persistUser();
        postId = blogPostRepository.saveAndFlush(BlogPostEntity.builder()
                .userId(userId).authorId(userId).slug("delegated-" + key).title("元題").body("元本文")
                .readingTimeMinutes((short) 1).build()).getId();
    }

    @Test
    @DisplayName("restoreRevision: リビジョンから復元でき、記事の題が書き戻る")
    void restoreRevisionは書き込める() {
        Long revisionId = revisionRepository.saveAndFlush(BlogPostRevisionEntity.builder()
                .blogPostId(postId).revisionNumber(1).title("旧題").body("旧本文").editorId(userId).build()).getId();

        blogPostService.restoreRevision(postId, revisionId, userId);

        assertThat(jdbcTemplate.queryForObject("SELECT title FROM blog_posts WHERE id = ?", String.class, postId))
                .isEqualTo("旧題");
    }

    @Test
    @DisplayName("sharePost / revokeShare: 共有を作成でき、取り消すと行が消える")
    void sharePostとrevokeShareは書き込める() {
        Long teamId = transactionTemplate.execute(s -> TeamOrgFixtureHelper.insertTeam(em, "委譲チーム", "deleg-" + key));

        SharePostResponse shared = blogPostService.sharePost(postId, userId, new SharePostRequest(teamId, null));

        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM blog_post_shares WHERE id = ?", Long.class, shared.getShareId())).isEqualTo(1L);

        blogPostService.revokeShare(postId, shared.getShareId(), userId);

        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM blog_post_shares WHERE id = ?", Long.class, shared.getShareId())).isZero();
    }

    @Test
    @DisplayName("issuePreviewToken / revokePreviewToken: トークンが DB に書かれ、無効化で消える")
    void プレビュートークンは書き込める() {
        blogPostService.issuePreviewToken(postId, userId);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT preview_token_hash FROM blog_posts WHERE id = ?", String.class, postId)).isNotBlank();

        blogPostService.revokePreviewToken(postId, userId);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT preview_token_hash FROM blog_posts WHERE id = ?", String.class, postId)).isNull();
    }

    private Long persistUser() {
        String email = "delegated-tx-" + key + "@example.com";
        return transactionTemplate.execute(status -> {
            em.createNativeQuery("INSERT INTO users (email, last_name, first_name, display_name, status, "
                            + "is_searchable, handle_searchable, contact_approval_required, online_visibility, "
                            + "dm_receive_from, encryption_key_version, locale, timezone, reporting_restricted, "
                            + "follow_list_visibility, care_notification_enabled, offline_only, created_at, updated_at) "
                            + "VALUES (:email, '委譲', 'tx', 'tx委譲', 'ACTIVE', 1, 1, 1, 'NOBODY', 'ANYONE', 1, "
                            + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                    .setParameter("email", email).executeUpdate();
            return ((Number) em.createNativeQuery("SELECT id FROM users WHERE email = :email")
                    .setParameter("email", email).getSingleResult()).longValue();
        });
    }
}
