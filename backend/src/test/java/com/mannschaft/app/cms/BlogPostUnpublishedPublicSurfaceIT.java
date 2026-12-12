package com.mannschaft.app.cms;

import com.mannschaft.app.cms.dto.BlogPostResponse;
import com.mannschaft.app.cms.dto.PublishRequest;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.cms.service.BlogPostService;
import com.mannschaft.app.cms.service.BlogRanchEnabledQueueFacade;
import com.mannschaft.app.cms.service.BlogRanchNativeOperationFacade;
import com.mannschaft.app.cms.service.BlogScheduledPublishBatchService;
import com.mannschaft.app.cms.service.BlogScheduledPublishService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.dashboard.service.ScopeWidgetSummaryService;
import com.mannschaft.app.publicview.service.PublicPostCommentService;
import com.mannschaft.app.social.announcement.AnnouncementSourcePublicationGuard;
import com.mannschaft.app.social.announcement.AnnouncementSourceType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261202-1047 非公開（UNPUBLISHED）記事が公開面から消え、再公開で戻ること（試練）。
 *
 * <p>公開面は status = PUBLISHED の一致で絞っているため、UNPUBLISHED は構造的に出ない。本クラスは各経路の
 * 入口（公開 API の Repository クエリ・公開コメント・サイトマップ・RSS・公開プロフィール・ダッシュボード・
 * お知らせ）で「公開中は出る → 非公開化で消える → 再公開で戻る」を実 MySQL で確かめる。
 * 詳細（slug）は {@code BlogPostUnpublishedStatusIT}、キーワード検索は {@code GlobalSearchArticleVisibilityIT}
 * の公開状態（R1）で確かめる。E2E は後工程の実機で行う。</p>
 *
 * <ul>
 *   <li>AC-4: published_at が過去の UNPUBLISHED は予約公開バッチで PUBLISHED に戻らない。</li>
 *   <li>AC-5: 再公開しても牧場の報酬（outbox）は二重に作られない。</li>
 *   <li>AC-15: 非公開化で各公開面から消える。</li>
 *   <li>AC-16: 再公開で各公開面に戻る（お知らせも復帰）。</li>
 * </ul>
 *
 * <p><b>クラスに {@code @Transactional} を付けない</b> — 非公開化・再公開は本番と同じく Controller と同じ入口
 * （{@link BlogRanchNativeOperationFacade}、取引の外でだけ働く）から呼び、各経路をコミット後に観測するため。
 * 作ったデータは {@link #cleanUp()} で消す。</p>
 *
 * <p>牧場の受付キューは既定で容量 0（無効）であり、そのままでは outbox が一度も書かれず AC-5 が空振りする。
 * AC-5 だけは容量を与えたキューで実 Bean の facade を組み立て直し（{@link BlogRanchEnabledQueueFacade}）、
 * 初公開で outbox が増えること（陽性対照）を同じテストで示す。{@code @TestPropertySource} で容量を与えると
 * Spring コンテキストの構成キーが増える（CMP-261111-0508 の番人が止める）ため、共通の構成のまま行う。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261202-1047 非公開記事の公開面（試練）")
class BlogPostUnpublishedPublicSurfaceIT extends AbstractMySqlIntegrationTest {

    private static final String UNPUBLISHED = "UNPUBLISHED";
    private static final AtomicLong SEQ = new AtomicLong(1_047_000_000L);

    @Autowired private BlogPostRepository postRepository;
    @Autowired private BlogPostService postService;
    @Autowired private BlogRanchNativeOperationFacade ranchNative;
    @Autowired private BlogScheduledPublishBatchService batchService;
    @Autowired private BlogScheduledPublishService scheduledPublishService;
    @Autowired private PublicPostCommentService publicPostCommentService;
    @Autowired private ScopeWidgetSummaryService widgetSummaryService;
    @Autowired private AnnouncementSourcePublicationGuard announcementGuard;
    @Autowired private TransactionTemplate transactionTemplate;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ApplicationContext context;

    @PersistenceContext
    private EntityManager em;

    private String key;
    private Long teamId;
    private Long orgId;
    private Long authorId;
    private final List<Long> postIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        key = UUID.randomUUID().toString().substring(0, 8);
        authorId = SEQ.incrementAndGet();
        transactionTemplate.executeWithoutResult(status -> {
            teamId = TeamOrgFixtureHelper.insertTeam(em, "非公開の公開面チーム", "bus-team-" + key);
            orgId = TeamOrgFixtureHelper.insertOrganization(em, "非公開の公開面組織", "bus-org-" + key);
            MembershipTestHelper.insertActiveUser(em, authorId);
            // CMP-261207-0832: チーム・組織の記事を書けるのはスコープ管理者だけ。作者を両スコープの ADMIN にする
            MembershipTestHelper.insertUserRole(em, authorId, "ADMIN", teamId, null);
            MembershipTestHelper.insertUserRole(em, authorId, "ADMIN", null, orgId);
        });
    }

    @AfterEach
    void cleanUp() {
        for (Long id : postIds) {
            jdbc.update("DELETE FROM public_post_comments WHERE post_id = ?", id);
            jdbc.update("DELETE FROM blog_posts WHERE id = ?", id);
        }
        jdbc.update("DELETE FROM blog_ranch_outboxes WHERE recipient_user_id = ?", authorId);
        jdbc.update("DELETE FROM blog_ranch_witnesses WHERE recipient_user_id = ?", authorId);
        jdbc.update("DELETE FROM user_roles WHERE user_id = ?", authorId);
        jdbc.update("DELETE FROM teams WHERE id = ?", teamId);
        jdbc.update("DELETE FROM organizations WHERE id = ?", orgId);
        jdbc.update("DELETE FROM users WHERE id = ?", authorId);
    }

    @Test
    @DisplayName("AC-15・AC-16: チーム記事は公開 API（一覧・詳細）・公開コメント・サイトマップ・RSS・公開プロフィール・ダッシュボード・お知らせから非公開化で消え、再公開で戻る")
    void チーム記事の公開面() {
        Long postId = seedPublished(teamId, null);

        assertLifecycle(postId, Map.of(
                "公開チームの投稿一覧", () -> postRepository.findPublicPostsByTeamId(teamId, PageRequest.of(0, 20))
                        .getContent().stream().anyMatch(p -> p.getId().equals(postId)),
                "公開チームの投稿詳細", () -> postRepository.findPublicPostByTeamIdAndId(teamId, postId).isPresent(),
                "公開コメント", () -> commentsAvailable(postId),
                "サイトマップ", () -> postRepository.findAllPublicPostsByTeam(List.of(teamId)).stream()
                        .anyMatch(p -> p.getId().equals(postId)),
                "RSS", () -> postService.listPublicPostsForFeed(teamId, null).stream()
                        .map(BlogPostResponse::getId).anyMatch(postId::equals),
                "公開プロフィール", () -> postRepository.findPublicPostsByAuthorId(authorId, PageRequest.of(0, 20))
                        .getContent().stream().anyMatch(p -> p.getId().equals(postId)),
                "ダッシュボードの最新記事", () -> widgetSummaryService.buildLatestBlogPosts("TEAM", teamId).stream()
                        .anyMatch(m -> postId.equals(m.get("id"))),
                "お知らせ", () -> announcementGuard.isPublished(AnnouncementSourceType.BLOG_POST, postId)));
    }

    @Test
    @DisplayName("AC-15・AC-16: 組織記事は公開 API（一覧・詳細）・サイトマップ・RSS・ダッシュボード・お知らせから非公開化で消え、再公開で戻る")
    void 組織記事の公開面() {
        Long postId = seedPublished(null, orgId);

        assertLifecycle(postId, Map.of(
                "公開組織の投稿一覧", () -> postRepository.findPublicPostsByOrganizationId(orgId, PageRequest.of(0, 20))
                        .getContent().stream().anyMatch(p -> p.getId().equals(postId)),
                "公開組織の投稿詳細", () -> postRepository.findPublicPostByOrganizationIdAndId(orgId, postId).isPresent(),
                "サイトマップ", () -> postRepository.findAllPublicPostsByOrganization(List.of(orgId)).stream()
                        .anyMatch(p -> p.getId().equals(postId)),
                "RSS", () -> postService.listPublicPostsForFeed(null, orgId).stream()
                        .map(BlogPostResponse::getId).anyMatch(postId::equals),
                "ダッシュボードの最新記事", () -> widgetSummaryService.buildLatestBlogPosts("ORGANIZATION", orgId).stream()
                        .anyMatch(m -> postId.equals(m.get("id"))),
                "お知らせ", () -> announcementGuard.isPublished(AnnouncementSourceType.BLOG_POST, postId)));
    }

    @Test
    @DisplayName("AC-4: published_at が過去の UNPUBLISHED は予約公開バッチの対象にならず、バッチ後も UNPUBLISHED のまま")
    void ac4_非公開記事は予約公開バッチで戻らない() {
        Long postId = seedPublished(teamId, null);
        changeStatus(postId, UNPUBLISHED);

        assertThat(scheduledPublishService.findDuePostIds(LocalDateTime.now())).doesNotContain(postId);
        batchService.publishScheduledPosts();

        BlogPostEntity reloaded = postRepository.findById(postId).orElseThrow();
        assertThat(reloaded.getStatus().name()).isEqualTo(UNPUBLISHED);
        assertThat(reloaded.getPublishedAt()).isNotNull();
    }

    @Test
    @DisplayName("AC-5: 初公開で牧場の報酬（outbox）は1件作られ、その後の非公開化・再公開では増えない")
    void ac5_再公開で報酬は二重に作られない() {
        // 受付キューを有効にした facade（共有コンテキストの実 Bean から組む。共有 Bean は差し替えない）
        try (BlogRanchEnabledQueueFacade enabled = new BlogRanchEnabledQueueFacade(context, 16)) {
            BlogRanchNativeOperationFacade withQueue = enabled.facade();

            // 陽性対照: DRAFT からの初公開では、この記事の outbox が +1 される（受付キュー経由の非同期書込み）
            Long postId = seedDraft(teamId);
            long beforeFirst = outboxCount(postId);
            changeStatus(withQueue, postId, "PUBLISHED");
            long afterFirst = awaitOutbox(postId, beforeFirst + 1);
            assertThat(afterFirst).as("初公開で outbox が増える（陽性対照）").isEqualTo(beforeFirst + 1);

            changeStatus(withQueue, postId, UNPUBLISHED);
            changeStatus(withQueue, postId, "PUBLISHED");

            assertThat(postRepository.findById(postId).orElseThrow().getStatus()).isEqualTo(PostStatus.PUBLISHED);
            // 書込みは非同期のため、増えないことは猶予の後に確かめる
            sleepQuietly(2000);
            assertThat(outboxCount(postId)).as("非公開化・再公開では増えない").isEqualTo(afterFirst);
        }
    }

    // ── ヘルパー ──

    /** 公開中は全経路に出る → 非公開化で全経路から消える → 再公開で全経路に戻る。 */
    private void assertLifecycle(Long postId, Map<String, BooleanSupplier> surfaces) {
        surfaces.forEach((name, visible) -> assertThat(visible.getAsBoolean()).as("公開中: " + name).isTrue());

        changeStatus(postId, UNPUBLISHED);
        assertThat(postRepository.findById(postId).orElseThrow().getStatus().name()).isEqualTo(UNPUBLISHED);
        surfaces.forEach((name, visible) -> assertThat(visible.getAsBoolean()).as("非公開: " + name).isFalse());

        changeStatus(postId, "PUBLISHED");
        surfaces.forEach((name, visible) -> assertThat(visible.getAsBoolean()).as("再公開: " + name).isTrue());
    }

    /** Controller と同じ入口（牧場の本人保護付き → 通常）で状態を変える。 */
    private void changeStatus(Long postId, String status) {
        changeStatus(ranchNative, postId, status);
    }

    private void changeStatus(BlogRanchNativeOperationFacade facade, Long postId, String status) {
        PublishRequest request = new PublishRequest(status, null, null);
        facade.changeStatus(postId, authorId, request, false)
                .orElseGet(() -> postService.changeStatus(postId, authorId, request));
    }

    private boolean commentsAvailable(Long postId) {
        try {
            publicPostCommentService.getComments(postId, PageRequest.of(0, 20));
            return true;
        } catch (BusinessException e) {
            assertThat(e.getErrorCode().getCode()).isEqualTo("PUBLIC_008");
            return false;
        }
    }

    /** outbox の非同期書込みを最大 15 秒待つ。到達しなければ最後の件数を返す。 */
    private long awaitOutbox(Long postId, long expected) {
        long deadline = System.currentTimeMillis() + 15_000;
        long count = outboxCount(postId);
        while (count < expected && System.currentTimeMillis() < deadline) {
            sleepQuietly(200);
            count = outboxCount(postId);
        }
        return count;
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 対象記事の初公開報酬（canonical_key = BLOG_FIRST_PUBLISH|LONG|{記事ID}）の outbox 件数。 */
    private long outboxCount(Long postId) {
        byte[] canonicalKey = ("BLOG_FIRST_PUBLISH|LONG|" + postId).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM blog_ranch_outboxes WHERE canonical_key = ?", Long.class, (Object) canonicalKey);
        return count == null ? 0 : count;
    }

    private Long seedDraft(Long team) {
        BlogPostEntity saved = postRepository.saveAndFlush(BlogPostEntity.builder()
                .teamId(team).authorId(authorId)
                .title("初公開の記事 " + key).slug("unpub-draft-" + UUID.randomUUID()).body("本文")
                .postType(PostType.BLOG).visibility(Visibility.PUBLIC).priority(PostPriority.NORMAL)
                .status(PostStatus.DRAFT)
                .readingTimeMinutes((short) 1)
                .build());
        postIds.add(saved.getId());
        return saved.getId();
    }

    private Long seedPublished(Long team, Long org) {
        BlogPostEntity saved = postRepository.saveAndFlush(BlogPostEntity.builder()
                .teamId(team).organizationId(org).authorId(authorId)
                .title("公開面の記事 " + key).slug("unpub-surface-" + UUID.randomUUID()).body("本文")
                .postType(PostType.BLOG).visibility(Visibility.PUBLIC).priority(PostPriority.NORMAL)
                .status(PostStatus.PUBLISHED).publishedAt(LocalDateTime.now().minusDays(3))
                .readingTimeMinutes((short) 1)
                .build());
        postIds.add(saved.getId());
        return saved.getId();
    }
}
