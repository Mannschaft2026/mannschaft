package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.PostPriority;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.dto.PublishRequest;
import com.mannschaft.app.cms.dto.SharePostRequest;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.cms.repository.BlogPostRevisionRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.publicview.dto.PublicPostCommentRequest;
import com.mannschaft.app.publicview.error.PublicViewErrorCode;
import com.mannschaft.app.publicview.service.PublicPostCommentService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.PersistenceContext;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ブログ予約公開の実 MySQL 結合テスト（issue #2616・試練）。
 *
 * <h2>受け入れ条件の対応</h2>
 * <ul>
 *   <li><b>AC-4</b>: 予約中（DRAFT ＋ 未来 published_at）の記事は公開一覧に出現しない</li>
 *   <li><b>AC-5</b>: 同記事は sitemap・RSS/Atom・公開プロフィール投稿一覧にも出現しない</li>
 *   <li><b>AC-6</b>: 同記事は共有不可・公開コメント不可</li>
 *   <li><b>AC-7</b>: バッチが対象を拾い PUBLISHED へ遷移させる</li>
 *   <li><b>AC-8</b>: 遷移後は公開一覧に出現する</li>
 *   <li><b>AC-9</b>: 境界値 —（基準時刻と同値なら遷移する／1 秒先は遷移しない）</li>
 *   <li><b>AC-12</b>: published_at が NULL の DRAFT は遷移しない</li>
 *   <li><b>AC-13</b>: 論理削除済み（deleted_at 非 NULL）は遷移しない</li>
 *   <li><b>AC-15</b>: 対象抽出が件数比例のクエリ（N+1）を出さず、取得件数に上限がある</li>
 *   <li><b>AC-18</b>: 公開済み記事を DRAFT へ戻すと published_at が NULL になる（勝手な再公開の根治）</li>
 *   <li><b>AC-19</b>: 公開中の記事をリビジョン復元しても PUBLISHED のまま公開日時を保つ（CMP-261206-2116 で改訂。旧: 復元で DRAFT に戻った記事はバッチに拾われない）</li>
 *   <li><b>AC-20</b>: 予約中（DRAFT ＋ 未来 published_at）の記事は再保存・更新しても予約が維持される</li>
 *   <li><b>AC-21</b>: 予約中の DRAFT を復元しても予約は保たれ、予約時刻に復元後の中身で公開される（CMP-261206-2116）</li>
 * </ul>
 *
 * <p><b>クラスに {@code @Transactional} を付けない</b> — 実処理は
 * {@code REQUIRES_NEW} で 1 件ずつコミットするため、テストの tx に巻き込むと
 * コミットの実観測ができなくなる（{@code ReservationPendingExpirePersistenceIntegrationTest} と同じ理由）。</p>
 */
@DisplayName("ブログ予約公開 永続化結合テスト（実MySQL・issue #2616）")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class BlogScheduledPublishPersistenceIntegrationTest extends AbstractMySqlIntegrationTest {

    @Autowired
    private BlogScheduledPublishBatchService batchService;
    @Autowired
    private BlogScheduledPublishService scheduledPublishService;
    @Autowired
    private BlogPostRepository postRepository;
    @Autowired
    private BlogPostService postService;
    @Autowired
    private BlogPostRevisionService revisionService;
    @Autowired
    private BlogPostRevisionRepository revisionRepository;
    @Autowired
    private BlogPostShareService shareService;
    @Autowired
    private PublicPostCommentService publicPostCommentService;
    @Autowired
    private EntityManagerFactory entityManagerFactory;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @PersistenceContext
    private EntityManager em;

    /** 他テストのシードと混ざらないための採番。 */
    private static final AtomicLong SEQ = new AtomicLong(970_000L);

    private static long nextId() {
        return SEQ.incrementAndGet();
    }

    // ────────────────────────────────────────────────────────────
    // シードヘルパー
    // ────────────────────────────────────────────────────────────

    /** 予約中の記事（DRAFT ＋ published_at）を作る。publishedAt に null を渡すと純粋な下書きになる。 */
    private BlogPostEntity seedPost(Long teamId, Long authorId, PostStatus status,
                                    LocalDateTime publishedAt) {
        return postRepository.saveAndFlush(BlogPostEntity.builder()
                .teamId(teamId)
                .authorId(authorId)
                .title("予約記事")
                .slug("scheduled-" + nextId())
                .body("本文")
                .postType(PostType.BLOG)
                .visibility(Visibility.PUBLIC)
                .priority(PostPriority.NORMAL)
                .status(status)
                .publishedAt(publishedAt)
                .readingTimeMinutes((short) 1)
                .build());
    }

    /** 個人記事版の {@link #seedPost}（user_id = author_id）。 */
    private BlogPostEntity seedPersonalPost(Long authorId, PostStatus status, LocalDateTime publishedAt) {
        return postRepository.saveAndFlush(BlogPostEntity.builder()
                .userId(authorId)
                .authorId(authorId)
                .title("予約記事")
                .slug("scheduled-" + nextId())
                .body("本文")
                .postType(PostType.BLOG)
                .visibility(Visibility.PUBLIC)
                .priority(PostPriority.NORMAL)
                .status(status)
                .publishedAt(publishedAt)
                .readingTimeMinutes((short) 1)
                .build());
    }

    private BlogPostEntity reload(Long postId) {
        return postRepository.findById(postId).orElseThrow();
    }

    private Statistics statistics() {
        return entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
    }

    // ────────────────────────────────────────────────────────────
    // AC-4 / AC-5 / AC-8: 公開系クエリからの露出
    // ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("AC-4 / AC-5 / AC-8: 予約中は公開系クエリに一切出ず、バッチ遷移後に出現する")
    void ac4_ac5_ac8_予約中は公開系に出ず遷移後に出る() {
        Long teamId = nextId();
        Long authorId = nextId();
        LocalDateTime future = LocalDateTime.now().plusHours(3);
        BlogPostEntity scheduled = seedPost(teamId, authorId, PostStatus.DRAFT, future);
        Long postId = scheduled.getId();

        // --- AC-4: 公開一覧（チーム）
        assertThat(postRepository.findPublicPostsByTeamId(teamId, PageRequest.of(0, 20)))
                .as("予約中記事は公開一覧に出ない（status が DRAFT のため構造的に漏れない）")
                .isEmpty();
        assertThat(postRepository.findPublicPostByTeamIdAndId(teamId, postId))
                .as("単票取得も 404 相当（空）")
                .isEmpty();

        // --- AC-5: sitemap / RSS / 公開プロフィール
        assertThat(postRepository.findAllPublicPostsByTeam(List.of(teamId)))
                .as("sitemap に予約中記事の URL を配ってはならない")
                .isEmpty();
        assertThat(postRepository.findTop20ByTeamIdAndStatusOrderByPublishedAtDesc(
                teamId, PostStatus.PUBLISHED))
                .as("RSS/Atom フィードにも出ない")
                .isEmpty();
        assertThat(postRepository.findPublicPostsByAuthorId(authorId, PageRequest.of(0, 20)))
                .as("公開プロフィールの投稿一覧にも出ない")
                .isEmpty();

        // --- AC-8: 公開時刻を過ぎたものとしてバッチを回すと公開系に出現する
        // published_at を過去へ倒して「公開時刻に達した」状態を作る
        postRepository.saveAndFlush(reload(postId).toBuilder()
                .publishedAt(LocalDateTime.now().minusMinutes(1))
                .build());

        Integer published = batchService.publishScheduledPosts();

        // バッチはスコープ横断（全チーム・全組織）で対象を拾うため、戻り値の件数そのものを
        // 「ちょうど 1」で固定することはできない。本クラスは @Transactional を付けず実 DB に
        // コミットするため、同一 DB を共有する兄弟テスト（AC-9 が基準時刻ちょうどの予約記事を
        // 残す等）が同じ回に拾われるからである。
        // ただし戻り値を isPositive() だけで済ませると「何か 1 件公開された」しか言えず検証が
        // 弱い。そこで teamId をテストごとに一意採番（nextId()）している性質を使い、
        // 「このテスト専用スコープでちょうど 1 件が公開された」という厳密な件数 assert を
        // 別途置いて弱体化を補う。
        assertThat(published).as("バッチが公開を行った（本記事を含む）").isPositive();
        assertThat(reload(postId).getStatus()).isEqualTo(PostStatus.PUBLISHED);
        Page<BlogPostEntity> publicPosts =
                postRepository.findPublicPostsByTeamId(teamId, PageRequest.of(0, 20));
        assertThat(publicPosts.getContent())
                .as("遷移後は公開一覧に出現する（本テスト専用 teamId でちょうど 1 件）")
                .extracting(BlogPostEntity::getId)
                .containsExactly(postId);
    }

    // ────────────────────────────────────────────────────────────
    // AC-6: 共有・公開コメント
    // ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("AC-6: 予約中記事は共有できず、公開コメントも受け付けない")
    void ac6_予約中は共有もコメントもできない() {
        // 共有（個人用の共有経路）は個人記事専用（CMP-261202-1740）。チーム記事を土台にすると
        // 予約の判定より前に「個人スコープでない」404 CMS_001 で落ち、予約の拒否を確かめられない。
        Long authorId = nextId();
        BlogPostEntity scheduled =
                seedPersonalPost(authorId, PostStatus.DRAFT, LocalDateTime.now().plusHours(3));
        Long postId = scheduled.getId();

        assertThatThrownBy(() ->
                shareService.sharePost(postId, authorId, new SharePostRequest(nextId(), null)))
                .as("公開前（予約中）の記事を他スコープへ共有させてはならない")
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(CmsErrorCode.SCHEDULED_POST_SHARE_NOT_ALLOWED));

        assertThatThrownBy(() -> publicPostCommentService.postComment(
                postId, authorId, new PublicPostCommentRequest("コメント")))
                .as("予約中記事は status != PUBLISHED なので公開コメントを受け付けない")
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(PublicViewErrorCode.PUBLIC_008));
        // PUBLIC_008 は投稿者不在でも返るため、拒否の原因が記事側（予約中＝公開コメント対象外）であることを
        // 記事の判定で確かめる。同じ作者・同じ土台の公開済み記事は対象になる（対照）。
        Long publishedControlId =
                seedPersonalPost(authorId, PostStatus.PUBLISHED, LocalDateTime.now().minusHours(1)).getId();
        assertThat(postRepository.isPubliclyCommentable(publishedControlId))
                .as("対照: 同じ土台の公開済み記事は公開コメントの対象").isTrue();
        assertThat(postRepository.isPubliclyCommentable(postId))
                .as("予約中の記事は公開コメントの対象外").isFalse();
    }

    // ────────────────────────────────────────────────────────────
    // AC-9: 境界値
    // ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("AC-9: published_at が基準時刻と同値なら対象、1秒先は対象外")
    void ac9_境界値は同値を含み1秒先を含まない() {
        Long teamId = nextId();
        Long authorId = nextId();
        // DATETIME はマイクロ秒未満を丸めるため、秒精度に切り捨てて厳密に比較する
        LocalDateTime base = LocalDateTime.now().withNano(0);
        Long exactId = seedPost(teamId, authorId, PostStatus.DRAFT, base).getId();
        Long oneSecondLaterId =
                seedPost(teamId, authorId, PostStatus.DRAFT, base.plusSeconds(1)).getId();

        List<Long> due = scheduledPublishService.findDuePostIds(base);

        assertThat(due)
                .as("published_at <= baseTime（同値を含む）が対象")
                .contains(exactId)
                .doesNotContain(oneSecondLaterId);
    }

    // ────────────────────────────────────────────────────────────
    // AC-12 / AC-13: 対象外条件
    // ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("AC-12: published_at が NULL の DRAFT は遷移しない")
    void ac12_publishedAtがNULLの下書きは対象外() {
        Long teamId = nextId();
        Long authorId = nextId();
        Long draftId = seedPost(teamId, authorId, PostStatus.DRAFT, null).getId();

        List<Long> due = scheduledPublishService.findDuePostIds(LocalDateTime.now());
        assertThat(due).as("published_at IS NOT NULL が対象条件").doesNotContain(draftId);

        batchService.publishScheduledPosts();
        assertThat(reload(draftId).getStatus())
                .as("純粋な下書きが勝手に公開されてはならない")
                .isEqualTo(PostStatus.DRAFT);
    }

    @Test
    @DisplayName("AC-13: 論理削除済みの予約記事は遷移しない")
    void ac13_論理削除済みは対象外() {
        Long teamId = nextId();
        Long authorId = nextId();
        BlogPostEntity post =
                seedPost(teamId, authorId, PostStatus.DRAFT, LocalDateTime.now().minusMinutes(1));
        Long postId = post.getId();
        post.softDelete();
        postRepository.saveAndFlush(post);

        List<Long> due = scheduledPublishService.findDuePostIds(LocalDateTime.now());

        assertThat(due)
                .as("deleted_at IS NULL が対象条件（削除済み記事が復活公開されると事故になる）")
                .doesNotContain(postId);
    }

    // ────────────────────────────────────────────────────────────
    // AC-15: 性能（固定クエリ本数・上限付き）
    // ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("AC-15: 対象抽出のクエリ本数が件数に比例しない（N+1 なし）")
    void ac15_対象抽出はN加1を出さない() {
        Long teamId = nextId();
        Long authorId = nextId();
        LocalDateTime past = LocalDateTime.now().minusMinutes(5);

        Statistics stats = statistics();
        stats.setStatisticsEnabled(true);

        seedPost(teamId, authorId, PostStatus.DRAFT, past);
        stats.clear();
        scheduledPublishService.findDuePostIds(LocalDateTime.now());
        long queriesForOne = stats.getPrepareStatementCount();

        for (int i = 0; i < 9; i++) {
            seedPost(nextId(), nextId(), PostStatus.DRAFT, past);
        }
        stats.clear();
        scheduledPublishService.findDuePostIds(LocalDateTime.now());
        long queriesForTen = stats.getPrepareStatementCount();

        assertThat(queriesForTen)
                .as("対象が 1 件でも 10 件でも発行クエリ本数は同じ（件数比例＝N+1 を禁じる）")
                .isEqualTo(queriesForOne);
    }

    @Test
    @DisplayName("AC-15: 1回の起動で処理する件数に上限がある（ロック超過による二重処理を防ぐ）")
    void ac15_取得件数に上限がある() {
        assertThat(BlogScheduledPublishService.MAX_POSTS_PER_RUN)
                .as("上限が無いと 1 回の起動が lockAtMostFor を超え、次回起動と二重処理になる")
                .isPositive();

        List<Long> due = scheduledPublishService.findDuePostIds(LocalDateTime.now());

        assertThat(due.size())
                .as("取得件数は MAX_POSTS_PER_RUN で頭打ちになる")
                .isLessThanOrEqualTo(BlogScheduledPublishService.MAX_POSTS_PER_RUN);
    }

    // ────────────────────────────────────────────────────────────
    // AC-18 / AC-19 / AC-20: 非公開化と予約の区別（勝手な再公開の根治）
    // ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("AC-18: 公開済み記事を DRAFT へ戻すと published_at が NULL になり再公開されない")
    void ac18_非公開化で公開日時が消える() {
        Long authorId = nextId();
        LocalDateTime past = LocalDateTime.now().minusDays(3);
        // CMP-261207-0832: チーム記事は作者でもスコープ管理者でなければ書けないため、作者本人が書ける個人記事で確かめる
        Long postId = seedPersonalPost(authorId, PostStatus.PUBLISHED, past).getId();

        postService.changeStatus(postId, authorId, new PublishRequest("DRAFT", null, null));

        BlogPostEntity reloaded = reload(postId);
        assertThat(reloaded.getStatus()).isEqualTo(PostStatus.DRAFT);
        assertThat(reloaded.getPublishedAt())
                .as("過去の published_at が残ると『公開時刻に達した予約記事』と区別できず"
                        + "毎分のバッチに勝手に再公開される")
                .isNull();

        assertThat(scheduledPublishService.findDuePostIds(LocalDateTime.now()))
                .as("非公開化した記事はバッチの対象に入らない")
                .doesNotContain(postId);

        batchService.publishScheduledPosts();
        assertThat(reload(postId).getStatus())
                .as("バッチを回しても非公開のままでなければならない")
                .isEqualTo(PostStatus.DRAFT);
    }

    @Test
    @DisplayName("AC-19（CMP-261206-2116 で改訂）: 公開中の記事をリビジョン復元しても PUBLISHED のまま公開日時を保ち、バッチを回しても変わらない")
    void ac19_リビジョン復元後も公開のまま() {
        Long authorId = nextId();
        LocalDateTime past = LocalDateTime.now().minusDays(2).withNano(0);
        // CMP-261207-0832: チーム記事は作者でもスコープ管理者でなければ書けないため、作者本人が書ける個人記事で確かめる
        BlogPostEntity post = seedPersonalPost(authorId, PostStatus.PUBLISHED, past);
        Long postId = post.getId();

        // 復元元のリビジョンを作る
        revisionService.saveRevision(post, authorId);
        Long revisionId = revisionRepository.findByBlogPostIdOrderByCreatedAtDesc(postId)
                .get(0).getId();

        revisionService.restoreRevision(postId, revisionId, authorId);

        BlogPostEntity restored = reload(postId);
        assertThat(restored.getStatus())
                .as("リビジョン復元は中身だけを戻す操作であり、公開を止めない（殿の裁可 2026-12-06）")
                .isEqualTo(PostStatus.PUBLISHED);
        assertThat(restored.getPublishedAt())
                .as("公開日時は復元前のまま")
                .isEqualTo(past);

        batchService.publishScheduledPosts();
        BlogPostEntity afterBatch = reload(postId);
        assertThat(afterBatch.getStatus()).isEqualTo(PostStatus.PUBLISHED);
        assertThat(afterBatch.getPublishedAt())
                .as("バッチ（DRAFT だけを走査）は公開中の記事の公開日時を書き換えない")
                .isEqualTo(past);
    }

    @Test
    @DisplayName("AC-20: 予約中（DRAFT ＋ 未来 published_at）は再保存・更新しても予約が維持される")
    void ac20_予約中の記事は予約が維持される() {
        Long authorId = nextId();
        LocalDateTime future = LocalDateTime.now().plusDays(1).withNano(0);
        // CMP-261207-0832: チーム記事は作者でもスコープ管理者でなければ書けないため、作者本人が書ける個人記事で確かめる
        Long postId = seedPersonalPost(authorId, PostStatus.DRAFT, future).getId();

        // DRAFT のまま再度 DRAFT へ変更しても予約設定は失われない（チーム記事では同じ状態への遷移は 409）
        postService.changeStatus(postId, authorId, new PublishRequest("DRAFT", null, null));

        BlogPostEntity reloaded = reload(postId);
        assertThat(reloaded.getStatus()).isEqualTo(PostStatus.DRAFT);
        assertThat(reloaded.getPublishedAt())
                .as("未来の published_at は『予約設定そのもの』であり消してはならない")
                .isEqualTo(future);

        assertThat(scheduledPublishService.findDuePostIds(LocalDateTime.now()))
                .as("予約時刻前なのでまだバッチ対象ではない")
                .doesNotContain(postId);
    }

    @Test
    @DisplayName("AC-21（CMP-261206-2116）: 予約中の DRAFT を復元しても予約は保たれ、予約時刻が来るとバッチが復元後の中身で公開する")
    void ac21_予約中の記事を復元すると予約時刻に復元後の中身で公開される() {
        Long authorId = nextId();
        LocalDateTime future = LocalDateTime.now().plusDays(1).withNano(0);
        // CMP-261207-0832: チーム記事は作者でもスコープ管理者でなければ書けないため、作者本人が書ける個人記事で確かめる
        Long postId = seedPersonalPost(authorId, PostStatus.DRAFT, future).getId();
        Long revisionId = revisionRepository.saveAndFlush(
                com.mannschaft.app.cms.entity.BlogPostRevisionEntity.builder()
                        .blogPostId(postId).revisionNumber(1).title("復元版の題").body("復元版の本文")
                        .editorId(authorId).build()).getId();

        revisionService.restoreRevision(postId, revisionId, authorId);

        BlogPostEntity restored = reload(postId);
        assertThat(restored.getStatus()).isEqualTo(PostStatus.DRAFT);
        assertThat(restored.getPublishedAt()).as("復元で予約を消さない").isEqualTo(future);
        assertThat(scheduledPublishService.findDuePostIds(LocalDateTime.now()))
                .as("予約時刻前なのでまだバッチ対象ではない")
                .doesNotContain(postId);

        // 予約時刻の到来を基準時刻で表す（バッチ本体と同じ抽出・遷移の経路を通す）
        LocalDateTime arrived = future.plusMinutes(1);
        assertThat(scheduledPublishService.findDuePostIds(arrived)).contains(postId);
        assertThat(scheduledPublishService.publishScheduledPost(postId, arrived)).isTrue();

        BlogPostEntity published = reload(postId);
        assertThat(published.getStatus()).isEqualTo(PostStatus.PUBLISHED);
        assertThat(published.getPublishedAt()).isEqualTo(future);
        assertThat(published.getTitle()).as("公開されるのは復元後の中身").isEqualTo("復元版の題");
        assertThat(published.getBody()).isEqualTo("復元版の本文");
    }

    // ────────────────────────────────────────────────────────────
    // チーム記事版（CMP-261207-0832: 操作者はチームの ADMIN。個人記事版と両方で確かめる）
    // ────────────────────────────────────────────────────────────

    /** 実在するチームとその ADMIN を確定させ、{@code [teamId, adminId]} を返す。 */
    private long[] seedTeamWithAdmin() {
        long adminId = nextId();
        return transactionTemplate.execute(status -> {
            Long teamId = TeamOrgFixtureHelper.insertTeam(em, "予約公開のチーム", "blog-sched-" + adminId);
            MembershipTestHelper.insertActiveUser(em, adminId);
            MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
            em.flush();
            return new long[] {teamId, adminId};
        });
    }

    @Test
    @DisplayName("AC-18（チーム記事・ADMIN）: 公開済みのチーム記事を ADMIN が DRAFT へ戻すと published_at が NULL になり再公開されない")
    void ac18_チーム記事_非公開化で公開日時が消える() {
        long[] team = seedTeamWithAdmin();
        Long postId = seedPost(team[0], nextId(), PostStatus.PUBLISHED, LocalDateTime.now().minusDays(3)).getId();

        postService.changeStatus(postId, team[1], new PublishRequest("DRAFT", null, null));

        assertThat(reload(postId).getStatus()).isEqualTo(PostStatus.DRAFT);
        assertThat(reload(postId).getPublishedAt()).isNull();
        batchService.publishScheduledPosts();
        assertThat(reload(postId).getStatus()).isEqualTo(PostStatus.DRAFT);
    }

    @Test
    @DisplayName("AC-19（チーム記事・ADMIN）: 公開中のチーム記事を ADMIN がリビジョン復元しても PUBLISHED のまま公開日時を保つ")
    void ac19_チーム記事_リビジョン復元後も公開のまま() {
        long[] team = seedTeamWithAdmin();
        LocalDateTime past = LocalDateTime.now().minusDays(2).withNano(0);
        BlogPostEntity post = seedPost(team[0], nextId(), PostStatus.PUBLISHED, past);
        revisionService.saveRevision(post, team[1]);
        Long revisionId = revisionRepository.findByBlogPostIdOrderByCreatedAtDesc(post.getId()).get(0).getId();

        revisionService.restoreRevision(post.getId(), revisionId, team[1]);

        BlogPostEntity restored = reload(post.getId());
        assertThat(restored.getStatus()).isEqualTo(PostStatus.PUBLISHED);
        assertThat(restored.getPublishedAt()).isEqualTo(past);
    }

    @Test
    @DisplayName("AC-20（チーム記事・ADMIN）: 予約中のチーム記事を DRAFT へ再度変える遷移は遷移表に無く 409 CMS_008 で、予約は維持される")
    void ac20_チーム記事_予約中の記事は予約が維持される() {
        long[] team = seedTeamWithAdmin();
        LocalDateTime future = LocalDateTime.now().plusDays(1).withNano(0);
        Long postId = seedPost(team[0], nextId(), PostStatus.DRAFT, future).getId();

        assertThatThrownBy(() -> postService.changeStatus(postId, team[1], new PublishRequest("DRAFT", null, null)))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(CmsErrorCode.INVALID_STATUS_TRANSITION);

        BlogPostEntity reloaded = reload(postId);
        assertThat(reloaded.getStatus()).isEqualTo(PostStatus.DRAFT);
        assertThat(reloaded.getPublishedAt()).isEqualTo(future);
    }

    @Test
    @DisplayName("AC-21（チーム記事・ADMIN）: 予約中のチーム記事を ADMIN が復元しても予約は保たれ、予約時刻に復元後の中身で公開される")
    void ac21_チーム記事_予約中の記事を復元すると予約時刻に復元後の中身で公開される() {
        long[] team = seedTeamWithAdmin();
        LocalDateTime future = LocalDateTime.now().plusDays(1).withNano(0);
        Long postId = seedPost(team[0], nextId(), PostStatus.DRAFT, future).getId();
        Long revisionId = revisionRepository.saveAndFlush(
                com.mannschaft.app.cms.entity.BlogPostRevisionEntity.builder()
                        .blogPostId(postId).revisionNumber(1).title("チーム復元版の題").body("チーム復元版の本文")
                        .editorId(team[1]).build()).getId();

        revisionService.restoreRevision(postId, revisionId, team[1]);

        assertThat(reload(postId).getStatus()).isEqualTo(PostStatus.DRAFT);
        assertThat(reload(postId).getPublishedAt()).isEqualTo(future);
        LocalDateTime arrived = future.plusMinutes(1);
        assertThat(scheduledPublishService.publishScheduledPost(postId, arrived)).isTrue();
        BlogPostEntity published = reload(postId);
        assertThat(published.getStatus()).isEqualTo(PostStatus.PUBLISHED);
        assertThat(published.getTitle()).isEqualTo("チーム復元版の題");
    }
}
