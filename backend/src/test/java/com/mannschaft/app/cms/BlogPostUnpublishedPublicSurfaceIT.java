package com.mannschaft.app.cms;

import com.mannschaft.app.cms.dto.BlogPostResponse;
import com.mannschaft.app.cms.dto.PublishRequest;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.cms.service.BlogPostService;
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
        });
    }

    @AfterEach
    void cleanUp() {
        for (Long id : postIds) {
            jdbc.update("DELETE FROM public_post_comments WHERE post_id = ?", id);
            jdbc.update("DELETE FROM blog_posts WHERE id = ?", id);
        }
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
    @DisplayName("AC-5: 非公開化・再公開で牧場の報酬（outbox）は増えない（一度公開を観測した記事は報酬なし）")
    void ac5_再公開で報酬は二重に作られない() {
        Long postId = seedPublished(teamId, null);
        long before = outboxCount();

        changeStatus(postId, UNPUBLISHED);
        changeStatus(postId, "PUBLISHED");

        assertThat(postRepository.findById(postId).orElseThrow().getStatus()).isEqualTo(PostStatus.PUBLISHED);
        assertThat(outboxCount()).isEqualTo(before);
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
        PublishRequest request = new PublishRequest(status, null, null);
        ranchNative.changeStatus(postId, authorId, request, false)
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

    private long outboxCount() {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM blog_ranch_outboxes", Long.class);
        return count == null ? 0 : count;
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
