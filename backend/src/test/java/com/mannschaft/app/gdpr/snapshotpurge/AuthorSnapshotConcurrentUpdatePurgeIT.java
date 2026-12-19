package com.mannschaft.app.gdpr.snapshotpurge;

import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.event.entity.EventEntity;
import com.mannschaft.app.event.repository.EventRepository;
import com.mannschaft.app.publicview.entity.PublicPostCommentEntity;
import com.mannschaft.app.publicview.repository.PublicPostCommentRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.timeline.entity.TimelinePostEntity;
import com.mannschaft.app.timeline.repository.TimelinePostRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261217-1530 検分 P1: 退会30日後の本名スナップショットの匿名化と、同じ行の通常の更新が並行したときに、
 * 古い本名が書き戻されないこと（匿名化が SUCCESS になった後に本名が復活しない）。
 *
 * <p>匿名化はネイティブ UPDATE で version を進めない。通常の更新が匿名化の前にエンティティを読み、匿名化の
 * コミット後に保存すると、全列 UPDATE が読んだ時点の本名を書き戻す（楽観ロックでも検出されない）。
 * 根治として {@code author_real_name_snapshot} を通常の更新から外した（{@code updatable = false}）。</p>
 *
 * <p>順序は「外側の取引でエンティティを読む → 別取引（REQUIRES_NEW）で匿名化をコミット → 外側で変更して保存・コミット」。
 * 実 DB・実リポジトリ Bean で、各ドメインの通常の更新に相当するエンティティの操作
 * （イベントの参加数加算・タイムラインの返信数加算〔返信時の親投稿の更新〕・ブログの編集・コメントの論理削除）を使う。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261217-1530 本名スナップショットの匿名化と並行する更新で本名が書き戻されない")
class AuthorSnapshotConcurrentUpdatePurgeIT extends AbstractMySqlIntegrationTest {

    private static final String WITHDRAWN = "退会済みユーザー";
    private static final String REAL_NAME = "山田 太郎";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager txManager;
    @Autowired private EventRepository eventRepository;
    @Autowired private com.mannschaft.app.event.repository.EventAuthorSnapshotRepository eventAuthorSnapshotRepository;
    @Autowired private TimelinePostRepository timelinePostRepository;
    @Autowired private BlogPostRepository blogPostRepository;
    @Autowired private PublicPostCommentRepository commentRepository;

    @Test
    @DisplayName("events: 読んだ後に匿名化がコミットされても、保存後は「退会済みユーザー」のまま（version 一致で保存は成功する）")
    void events() {
        long author = newAuthorId();
        long id = insertEvent(author);
        TransactionTemplate outer = new TransactionTemplate(txManager);
        outer.executeWithoutResult(status -> {
            EventEntity event = eventRepository.findById(id).orElseThrow();
            assertThat(event.getAuthorRealNameSnapshot()).isEqualTo(REAL_NAME);
            requiresNew().executeWithoutResult(s -> eventAuthorSnapshotRepository.anonymizeAuthorRealNameSnapshot(author, WITHDRAWN));
            event.incrementRegistrationCount();
            eventRepository.saveAndFlush(event);
        });
        assertThat(snapshot("events", id)).isEqualTo(WITHDRAWN);
        assertThat(jdbc.queryForObject("SELECT registration_count FROM events WHERE id = ?", Integer.class, id))
                .as("通常の更新そのものは反映される").isEqualTo(1);
    }

    @Test
    @DisplayName("timeline_posts: 返信時の親投稿の更新（返信数加算）が匿名化の後に保存されても本名は戻らない")
    void timelinePosts() {
        long author = newAuthorId();
        long id = insertTimelinePost(author);
        new TransactionTemplate(txManager).executeWithoutResult(status -> {
            TimelinePostEntity post = timelinePostRepository.findById(id).orElseThrow();
            assertThat(post.getAuthorRealNameSnapshot()).isEqualTo(REAL_NAME);
            requiresNew().executeWithoutResult(
                    s -> timelinePostRepository.anonymizeAuthorRealNameSnapshot(author, WITHDRAWN));
            post.incrementReplyCount();
            timelinePostRepository.saveAndFlush(post);
        });
        assertThat(snapshot("timeline_posts", id)).isEqualTo(WITHDRAWN);
        assertThat(jdbc.queryForObject("SELECT reply_count FROM timeline_posts WHERE id = ?", Integer.class, id))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("blog_posts: 直接投稿の編集が匿名化の後に保存されても本名は戻らない")
    void blogPosts() {
        long author = newAuthorId();
        long id = insertBlogPost(author);
        new TransactionTemplate(txManager).executeWithoutResult(status -> {
            BlogPostEntity post = blogPostRepository.findById(id).orElseThrow();
            assertThat(post.getAuthorRealNameSnapshot()).isEqualTo(REAL_NAME);
            requiresNew().executeWithoutResult(
                    s -> blogPostRepository.anonymizeAuthorRealNameSnapshot(author, WITHDRAWN));
            post.update("編集後の題名", post.getSlug(), "編集後の本文", null, null, post.getVisibility(),
                    post.getPriority(), (short) 1);
            blogPostRepository.saveAndFlush(post);
        });
        assertThat(snapshot("blog_posts", id)).isEqualTo(WITHDRAWN);
        assertThat(jdbc.queryForObject("SELECT title FROM blog_posts WHERE id = ?", String.class, id))
                .isEqualTo("編集後の題名");
    }

    @Test
    @DisplayName("public_post_comments: 論理削除が匿名化の後に保存されても本名は戻らない")
    void publicPostComments() {
        long author = newAuthorId();
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO public_post_comments (id, post_id, author_id, content, author_real_name_snapshot, "
                + "created_at, deleted_at) VALUES (?, ?, ?, 'こんにちは', ?, CURRENT_TIMESTAMP(6), NULL)",
                id.toString(), author, author, REAL_NAME);
        new TransactionTemplate(txManager).executeWithoutResult(status -> {
            PublicPostCommentEntity comment = commentRepository.findById(id).orElseThrow();
            assertThat(comment.getAuthorRealNameSnapshot()).isEqualTo(REAL_NAME);
            requiresNew().executeWithoutResult(s -> commentRepository.anonymizeRealNameSnapshot(author));
            comment.softDelete();
            commentRepository.saveAndFlush(comment);
        });
        assertThat(jdbc.queryForObject("SELECT author_real_name_snapshot FROM public_post_comments WHERE id = ?",
                String.class, id.toString())).isEqualTo(WITHDRAWN);
        assertThat(jdbc.queryForObject("SELECT deleted_at IS NOT NULL FROM public_post_comments WHERE id = ?",
                Boolean.class, id.toString())).isTrue();
    }

    // ---- 補助 ----

    private TransactionTemplate requiresNew() {
        TransactionTemplate t = new TransactionTemplate(txManager);
        t.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return t;
    }

    /** users に存在しない作者 ID（退会30日後に物理削除された作者に相当。他の試験と衝突しない帯）。 */
    private static long newAuthorId() {
        return 9_300_000_000L + ThreadLocalRandom.current().nextLong(1, 1_000_000_000L);
    }

    private String snapshot(String table, long id) {
        return jdbc.queryForObject("SELECT author_real_name_snapshot FROM " + table + " WHERE id = ?", String.class, id);
    }

    private long insertEvent(long author) {
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement("INSERT INTO events "
                    + "(scope_type, scope_id, slug, summary, status, visibility, is_approval_required, attendance_mode, "
                    + "registration_count, checkin_count, created_by, version, author_real_name_snapshot, public_visible, "
                    + "allow_proxy_attendance, is_proxy_auto_accept, organizer_reminder_sent_count, created_at, updated_at) "
                    + "VALUES ('TEAM', ?, ?, '並行更新', 'PUBLISHED', 'PUBLIC', false, 'REGISTRATION', 0, 0, ?, 0, ?, "
                    + "true, false, false, 0, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, author);
            ps.setString(2, "cmp1530-concurrent-" + UUID.randomUUID());
            ps.setLong(3, author);
            ps.setString(4, REAL_NAME);
            return ps;
        }, keys);
        return keys.getKey().longValue();
    }

    private long insertTimelinePost(long author) {
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement("INSERT INTO timeline_posts "
                    + "(scope_type, scope_id, user_id, posted_as_type, content, repost_count, status, is_pinned, "
                    + "reaction_count, reply_count, attachment_count, edit_count, share_with_friends, delivery_scope, "
                    + "is_ranch_origin_known, author_real_name_snapshot, public_visible, created_at, updated_at) "
                    + "VALUES ('TEAM', ?, ?, 'USER', '並行更新', 0, 'PUBLISHED', false, 0, 0, 0, 0, false, 'DIRECT', "
                    + "false, ?, true, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, author);
            ps.setLong(2, author);
            ps.setString(3, REAL_NAME);
            return ps;
        }, keys);
        return keys.getKey().longValue();
    }

    private long insertBlogPost(long author) {
        BlogPostEntity saved = new TransactionTemplate(txManager).execute(status -> blogPostRepository.saveAndFlush(
                BlogPostEntity.builder()
                        .teamId(author)
                        .authorId(author)
                        .title("並行更新")
                        .slug("cmp1530-concurrent-" + UUID.randomUUID())
                        .body("本文")
                        .authorRealNameSnapshot(REAL_NAME)
                        .build()));
        return saved.getId();
    }
}
