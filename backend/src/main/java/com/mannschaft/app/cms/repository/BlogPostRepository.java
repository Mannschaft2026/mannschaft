package com.mannschaft.app.cms.repository;

import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.visibility.BlogPostVisibilityProjection;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * ブログ記事リポジトリ。
 */
public interface BlogPostRepository extends JpaRepository<BlogPostEntity, Long> {

    /**
     * Entity初回loadの時点で行を排他ロック（SELECT ... FOR UPDATE）する。
     * current native 公開行のロックと、PUT・リビジョン復元の同一記事の直列化（リビジョン採番の衝突防止。
     * CMP-261205-0530）に使う。ロック付きの読み取りは待機後に最新のコミット済み行を読むため、
     * 呼び出し側の version 照合で並行更新の敗者を確実に検出できる。
     */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT bp FROM BlogPostEntity bp WHERE bp.id=:id")
    Optional<BlogPostEntity> findForPublicationUpdate(@Param("id") Long id);

    /**
     * 掲載元の個人記事の、掲載先チームにある生存中の写しを行ロック付きで取る（CMP-261207-0834。再申請の承認・即掲載）。
     * 一意キー {@code uq_bp_source_team_active} により高々 1 行。掲載元の記事行をロックした後に呼ぶ。
     */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT bp FROM BlogPostEntity bp WHERE bp.sourcePostId = :sourcePostId AND bp.teamId = :teamId")
    Optional<BlogPostEntity> findLiveTeamCopyForUpdate(@Param("sourcePostId") Long sourcePostId,
                                                       @Param("teamId") Long teamId);

    /** {@link #findLiveTeamCopyForUpdate} の組織版（一意キー {@code uq_bp_source_org_active}）。 */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT bp FROM BlogPostEntity bp WHERE bp.sourcePostId = :sourcePostId "
            + "AND bp.organizationId = :organizationId")
    Optional<BlogPostEntity> findLiveOrganizationCopyForUpdate(@Param("sourcePostId") Long sourcePostId,
                                                               @Param("organizationId") Long organizationId);

    /**
     * 掲載元の記事行を行ロックする（CMP-261207-0834。連動の取り下げの最初に取る。ロック順「掲載元 → 申請 → 写し」）。
     * 論理削除の直後の行も対象にするため、{@code @SQLRestriction} の掛からない native で引く。
     *
     * @param ids 掲載元の記事 ID
     * @return ロックできた記事 ID
     */
    @Query(value = "SELECT id FROM blog_posts WHERE id IN (:ids) ORDER BY id FOR UPDATE", nativeQuery = true)
    List<Long> lockPostIds(@Param("ids") Collection<Long> ids);

    /**
     * 利用者の生存中の個人記事（チーム・組織の記事でも写しでもない）の ID（CMP-261207-0834。退会申請の連動）。
     * ロックは取らない（呼び出し側が {@link #lockPostIds} で主キーごとにロックする。作者の索引を範囲でロックすると、
     * 並行の承認が写しの行を足すときの隙間ロックとぶつかってデッドロックになりうるため）。
     *
     * @param userId 作者
     * @return 個人記事の ID
     */
    @Query("SELECT bp.id FROM BlogPostEntity bp WHERE bp.userId = :userId AND bp.teamId IS NULL "
            + "AND bp.organizationId IS NULL AND bp.sourcePostId IS NULL")
    List<Long> findPersonalPostIdsOfUser(@Param("userId") Long userId);

    /**
     * 掲載元の記事の生存中の写しの ID を行ロック付きで取る（CMP-261207-0834。連動の取り下げ。件数に比例しない 1 本）。
     * ロック付きの読み取りにするのは、掲載元のロックを待つ間に並行の承認・即掲載がコミットした写しも確実に拾うため
     * （REPEATABLE READ の通常の読み取りは取引の開始時点の写ししか見せない。AC-87）。
     *
     * @param sourcePostIds 掲載元の記事 ID
     * @return 写しの記事 ID と、写しが指す申請 ID（BINARY(16)）の組
     */
    @Query(value = "SELECT id, publication_request_id FROM blog_posts WHERE source_post_id IN (:sourcePostIds) "
            + "AND deleted_at IS NULL ORDER BY id FOR UPDATE", nativeQuery = true)
    List<Object[]> lockLiveCopiesBySourcePostIdIn(@Param("sourcePostIds") Collection<Long> sourcePostIds);

    /**
     * 写しを一括で論理削除する（CMP-261207-0834。連動の取り下げ。写しの件数に比例しない 1 本の UPDATE）。
     * {@code version} を進め、読み込み済みの写しとの並行更新を楽観ロックで検知できるようにする。
     *
     * @param ids 写しの記事 ID
     * @param now 削除時刻
     * @return 論理削除した行数
     */
    @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true)
    @Query("UPDATE BlogPostEntity bp SET bp.deletedAt = :now, bp.updatedAt = :now, bp.version = bp.version + 1 "
            + "WHERE bp.id IN :ids AND bp.sourcePostId IS NOT NULL AND bp.deletedAt IS NULL")
    int softDeleteCopies(@Param("ids") Collection<Long> ids, @Param("now") LocalDateTime now);

    /**
     * プレビュートークンのハッシュ（{@code SecretTokenVault#hash}）で記事を引く。
     * {@code preview_token_hash} の一意索引の等値検索 1 本で引き、論理削除済みは {@code @SQLRestriction} が除外する。
     */
    Optional<BlogPostEntity> findByPreviewTokenHash(String previewTokenHash);

    boolean existsByIdAndTeamId(Long id, Long teamId);

    /** 指定状態の未削除記事が存在するか（{@code BlogPostPublicationStatusService} 用）。 */
    boolean existsByIdAndStatus(Long id, PostStatus status);

    /** 指定 ID のうち、指定状態の未削除記事の ID（{@code BlogPostPublicationStatusService} の一括判定用）。 */
    @Query("SELECT p.id FROM BlogPostEntity p WHERE p.id IN :ids AND p.status = :status")
    List<Long> findIdsByIdInAndStatus(@Param("ids") Collection<Long> ids, @Param("status") PostStatus status);

    boolean existsByIdAndOrganizationId(Long id, Long organizationId);

    String SEARCH_BY_TEAM = "SELECT * FROM blog_posts WHERE team_id = :teamId AND MATCH(title, body) AGAINST(:keyword IN BOOLEAN MODE) AND deleted_at IS NULL";
    String SEARCH_BY_ORG = "SELECT * FROM blog_posts WHERE organization_id = :orgId AND MATCH(title, body) AGAINST(:keyword IN BOOLEAN MODE) AND deleted_at IS NULL";

    /**
     * 予約公開バッチ用: 公開時刻に達した予約記事の ID を取得する（issue #2616・F06.1 §2210-2226）。
     *
     * <p>対象条件は {@code status = DRAFT AND published_at IS NOT NULL AND published_at <= :baseTime}。
     * 論理削除済みは {@code @SQLRestriction("deleted_at IS NULL")} が自動除外する
     * （削除済み記事が復活公開されると事故になる）。</p>
     *
     * <p><b>エンティティではなく ID だけを返す</b>: 実処理は 1 件ごとに
     * {@code REQUIRES_NEW} の別トランザクションで最新状態を取り直すため、抽出トランザクションの
     * managed エンティティを跨いで渡す意味がない。抽出は<b>常に 1 本のクエリ</b>で完結し、
     * 対象件数に比例したクエリ（N+1）を出さない（AC-15）。</p>
     *
     * <p>並びは {@code published_at ASC}（予約が古い順＝待たせている記事から公開する）。
     * 取得件数は呼び出し側が {@code Pageable} で上限化する。</p>
     *
     * @param baseTime 判定基準時刻
     * @param pageable 取得上限（{@code BlogScheduledPublishService.MAX_POSTS_PER_RUN}）
     * @return 公開時刻に達した予約記事の ID
     */
    @Query("SELECT bp.id FROM BlogPostEntity bp "
            + "WHERE bp.status = com.mannschaft.app.cms.PostStatus.DRAFT "
            + "AND bp.publishedAt IS NOT NULL "
            + "AND bp.publishedAt <= :baseTime "
            + "ORDER BY bp.publishedAt ASC, bp.id ASC")
    List<Long> findDueScheduledPostIds(@Param("baseTime") LocalDateTime baseTime, Pageable pageable);

    Page<BlogPostEntity> findByTeamIdAndStatusOrderByPinnedDescPublishedAtDesc(
            Long teamId, PostStatus status, Pageable pageable);

    Page<BlogPostEntity> findByOrganizationIdAndStatusOrderByPinnedDescPublishedAtDesc(
            Long organizationId, PostStatus status, Pageable pageable);

    Page<BlogPostEntity> findByUserIdAndStatusOrderByPublishedAtDesc(
            Long userId, PostStatus status, Pageable pageable);

    Page<BlogPostEntity> findByTeamIdOrderByPinnedDescCreatedAtDesc(Long teamId, Pageable pageable);

    Page<BlogPostEntity> findByOrganizationIdOrderByPinnedDescCreatedAtDesc(Long organizationId, Pageable pageable);

    Page<BlogPostEntity> findByUserIdOrderByCreatedAtDesc(Long userId, Pageable pageable);

    Optional<BlogPostEntity> findByTeamIdAndSlug(Long teamId, String slug);

    Optional<BlogPostEntity> findByOrganizationIdAndSlug(Long organizationId, String slug);

    Optional<BlogPostEntity> findByUserIdAndSlug(Long userId, String slug);

    // slug 一意性の事前確認（論理削除済みは @SQLRestriction で除外＝一意制約の生存行基準に一致）
    boolean existsByTeamIdAndSlug(Long teamId, String slug);

    boolean existsByOrganizationIdAndSlug(Long organizationId, String slug);

    boolean existsByUserIdAndSlug(Long userId, String slug);

    // 更新時の slug 一意性確認（自分自身を除く。照合順序で大文字小文字違いも重複と判定される）
    boolean existsByTeamIdAndSlugAndIdNot(Long teamId, String slug, Long id);

    boolean existsByOrganizationIdAndSlugAndIdNot(Long organizationId, String slug, Long id);

    boolean existsByUserIdAndSlugAndIdNot(Long userId, String slug, Long id);

    @Query(value = SEARCH_BY_TEAM, nativeQuery = true)
    Page<BlogPostEntity> searchByTeam(@Param("teamId") Long teamId, @Param("keyword") String keyword, Pageable pageable);

    @Query(value = SEARCH_BY_ORG, nativeQuery = true)
    Page<BlogPostEntity> searchByOrganization(@Param("orgId") Long orgId, @Param("keyword") String keyword, Pageable pageable);

    /**
     * 認証ユーザー自身のブログ記事をID指定で取得する（削除済み除外）。
     *
     * <p>authorId 不一致 / 削除済み / 不在 は全て空を返す（IDOR 対策）。</p>
     *
     * @param id       ブログ記事 ID
     * @param authorId 著者（認証ユーザー）ID
     * @return 該当する BlogPostEntity（存在しない場合は空）
     */
    Optional<BlogPostEntity> findByIdAndAuthorIdAndDeletedAtIsNull(Long id, Long authorId);

    long countBySeriesId(Long seriesId);

    /**
     * RSS/Atom フィード向け: チームスコープで公開済み記事を最大20件取得する。
     * 可視性フィルタリングは {@link com.mannschaft.app.common.visibility.ContentVisibilityChecker} に委譲するため
     * Visibility 条件を含まない。
     */
    List<BlogPostEntity> findTop20ByTeamIdAndStatusOrderByPublishedAtDesc(
            Long teamId, PostStatus status);

    /**
     * RSS/Atom フィード向け: 組織スコープで公開済み記事を最大20件取得する。
     * 可視性フィルタリングは {@link com.mannschaft.app.common.visibility.ContentVisibilityChecker} に委譲するため
     * Visibility 条件を含まない。
     */
    List<BlogPostEntity> findTop20ByOrganizationIdAndStatusOrderByPublishedAtDesc(
            Long organizationId, PostStatus status);

    /**
     * F00 共通可視性基盤 (BlogPostVisibilityResolver) 向けバルク射影取得。
     *
     * <p>{@code @SQLRestriction("deleted_at IS NULL")} は {@link BlogPostEntity} に
     * 付与されているが、constructor expression を使う本クエリでは適用されないため
     * WHERE 句で明示的に {@code deleted_at IS NULL} を指定する。
     *
     * <p>SQL 1 本で {@link BlogPostVisibilityProjection} を生成し、N+1 を防ぐ。
     *
     * @param ids 射影対象 blog_post_id 集合（空でない）
     * @return 実存する BlogPost の Projection リスト
     */
    /**
     * 課金ゲート判定用に、未削除記事の {@code id / team_id / organization_id} を生値のまま SQL 1 本で返す
     * （{@code BlogPostContentGateResolver#resolveForAccessBatch}。グローバル検索 ARTICLE のゲート判定）。
     *
     * @param ids 記事 ID 集合（空でない）
     * @return {@code [id, teamId, organizationId]} の行
     */
    @Query("SELECT bp.id, bp.teamId, bp.organizationId FROM BlogPostEntity bp"
            + " WHERE bp.id IN :ids AND bp.deletedAt IS NULL")
    List<Object[]> findGateTargetRowsByIdIn(@Param("ids") Collection<Long> ids);

    @Query("""
            SELECT new com.mannschaft.app.cms.visibility.BlogPostVisibilityProjection(
                bp.id,
                CASE
                    WHEN bp.teamId IS NOT NULL THEN 'TEAM'
                    WHEN bp.organizationId IS NOT NULL THEN 'ORGANIZATION'
                    ELSE NULL
                END,
                COALESCE(bp.teamId, bp.organizationId),
                bp.authorId,
                bp.visibilityTemplateId,
                bp.visibility,
                bp.status,
                bp.socialProfileId)
            FROM BlogPostEntity bp
            WHERE bp.id IN :ids AND bp.deletedAt IS NULL
            """)
    List<BlogPostVisibilityProjection> findVisibilityProjectionsByIdIn(
            @Param("ids") Collection<Long> ids);

    // ========================================================================
    // F19.1 Phase 1: 公開ページ用 ソース直 JOIN 方式での絞り込み
    //
    // §4.2 軍議追補に従い、announcement_feeds 経由ではなく blog_posts を直接
    // visibility = PUBLIC かつ status = PUBLISHED で取得する。
    // 設計書: docs/features/F19.1_public_pages_identity_disclosure.md §4.2 / §7.6
    // ========================================================================

    /**
     * F19.1 Phase 1: チームの公開ブログ記事一覧を取得する。
     *
     * <p>{@code visibility = PUBLIC} かつ {@code status = PUBLISHED} かつ未削除の
     * 記事のみ返す（{@code @SQLRestriction} で削除済みは自然に除外）。
     * 並び順は {@code publishedAt DESC, id DESC}（ページング安定性のため id を tiebreaker）。</p>
     *
     * @param teamId   対象チーム ID
     * @param pageable ページネーション
     * @return 公開記事ページ
     */
    @Query("SELECT bp FROM BlogPostEntity bp "
            + "WHERE bp.teamId = :teamId "
            + "AND bp.visibility = com.mannschaft.app.cms.Visibility.PUBLIC "
            + "AND bp.status = com.mannschaft.app.cms.PostStatus.PUBLISHED "
            + "AND bp.publicVisible = true "
            + "ORDER BY bp.publishedAt DESC, bp.id DESC")
    Page<BlogPostEntity> findPublicPostsByTeamId(@Param("teamId") Long teamId, Pageable pageable);

    /**
     * F19.1 Phase 1: 組織の公開ブログ記事一覧を取得する。
     *
     * @see #findPublicPostsByTeamId(Long, Pageable)
     */
    @Query("SELECT bp FROM BlogPostEntity bp "
            + "WHERE bp.organizationId = :organizationId "
            + "AND bp.visibility = com.mannschaft.app.cms.Visibility.PUBLIC "
            + "AND bp.status = com.mannschaft.app.cms.PostStatus.PUBLISHED "
            + "AND bp.publicVisible = true "
            + "ORDER BY bp.publishedAt DESC, bp.id DESC")
    Page<BlogPostEntity> findPublicPostsByOrganizationId(
            @Param("organizationId") Long organizationId, Pageable pageable);

    /**
     * 公開ページの記事一覧で titleHidden の有料記事を除くための走査用（CMP-261125-2120）。
     *
     * <p>絞り込みと並びは {@link #findPublicPostsByTeamId(Long, Pageable)} と同じ。件数（count）の問い合わせを
     * 発行しないよう {@link Slice} で返す（除外後の件数は呼び出し側が数える）。</p>
     *
     * @param teamId   対象チーム ID
     * @param pageable 走査の位置と件数
     * @return 公開記事の断片（次の有無だけを持つ）
     */
    @Query("SELECT bp FROM BlogPostEntity bp "
            + "WHERE bp.teamId = :teamId "
            + "AND bp.visibility = com.mannschaft.app.cms.Visibility.PUBLIC "
            + "AND bp.status = com.mannschaft.app.cms.PostStatus.PUBLISHED "
            + "AND bp.publicVisible = true "
            + "ORDER BY bp.publishedAt DESC, bp.id DESC")
    Slice<BlogPostEntity> scanPublicPostsByTeamId(@Param("teamId") Long teamId, Pageable pageable);

    /**
     * 組織版の走査用。
     *
     * @see #scanPublicPostsByTeamId(Long, Pageable)
     */
    @Query("SELECT bp FROM BlogPostEntity bp "
            + "WHERE bp.organizationId = :organizationId "
            + "AND bp.visibility = com.mannschaft.app.cms.Visibility.PUBLIC "
            + "AND bp.status = com.mannschaft.app.cms.PostStatus.PUBLISHED "
            + "AND bp.publicVisible = true "
            + "ORDER BY bp.publishedAt DESC, bp.id DESC")
    Slice<BlogPostEntity> scanPublicPostsByOrganizationId(
            @Param("organizationId") Long organizationId, Pageable pageable);

    /**
     * F19.1 Phase 1: チームの公開ブログ記事を ID 指定で取得する。
     *
     * <p>{@code teamId} 不一致 / PRIVATE / 未公開 / 削除済 / 不在 は全て空を返す
     * （IDOR 対策で 404 隠蔽。呼び出し側 Service で {@code orElseThrow}）。</p>
     */
    @Query("SELECT bp FROM BlogPostEntity bp "
            + "WHERE bp.id = :postId "
            + "AND bp.teamId = :teamId "
            + "AND bp.visibility = com.mannschaft.app.cms.Visibility.PUBLIC "
            + "AND bp.status = com.mannschaft.app.cms.PostStatus.PUBLISHED "
            + "AND bp.publicVisible = true")
    Optional<BlogPostEntity> findPublicPostByTeamIdAndId(
            @Param("teamId") Long teamId, @Param("postId") Long postId);

    /**
     * F19.1 Phase 1: 組織の公開ブログ記事を ID 指定で取得する。
     */
    @Query("SELECT bp FROM BlogPostEntity bp "
            + "WHERE bp.id = :postId "
            + "AND bp.organizationId = :organizationId "
            + "AND bp.visibility = com.mannschaft.app.cms.Visibility.PUBLIC "
            + "AND bp.status = com.mannschaft.app.cms.PostStatus.PUBLISHED "
            + "AND bp.publicVisible = true")
    Optional<BlogPostEntity> findPublicPostByOrganizationIdAndId(
            @Param("organizationId") Long organizationId, @Param("postId") Long postId);

    /**
     * F19.1 Phase 3 sitemap.xml 用: <b>公開チーム</b>配下の PUBLIC + PUBLISHED 投稿を全件取得する。
     *
     * <h3>親スコープの公開性まで見る理由（sitemap 固有の要件）</h3>
     * <p>投稿自身の可視性しか見ないと、<b>非公開チーム配下の PUBLIC 投稿</b>が sitemap に載る。
     * 単票 API なら「親が非公開なら 404」で守れるが、<b>sitemap は URL をそのまま検索エンジンに
     * 教える</b>ため、載せた時点で取り返しがつかない。しかも投稿 URL は
     * {@code /public/teams/{teamId}/posts/{postId}} という形で親 ID を含むため、
     * 「非公開チームが実在すること」と「その配下の投稿 ID」を同時に開示してしまう。
     * よって本メソッドは公開チーム ID 集合を受け取り、SQL の段で親スコープを絞り込む。</p>
     *
     * <p>絞り込みを SQL に降ろすのは、スコープごとに 1 本ずつ撃つ N+1 を避けるためでもある
     * （活動記録側の金型 {@code ActivityResultRepository#findPublicForSitemap} と同じ書き味）。</p>
     *
     * <p>sitemap は1時間キャッシュ前提のため N+1 を気にせず一括取得してよい。
     * {@code @SQLRestriction} により論理削除済み投稿は自動除外される。
     * {@code status = PUBLISHED} は<b>決して外さないこと</b>（下書きの URL を配ってしまう）。</p>
     *
     * <p>設計書: docs/features/F19.1_public_pages_identity_disclosure.md §9.2</p>
     *
     * <h3>空集合を渡してはならない（回避方式が金型と異なる）</h3>
     * <p>空集合は JPQL が {@code IN ()} を生成して SQL 構文エラーになるため渡せない。
     * 本メソッド群では、<b>呼び出し元が空集合のとき SQL を撃たずに早期 return する</b>
     * という約束で回避している（{@code SitemapQueryService#findPublicTeamPostEntries}）。
     * <b>番兵値は使わない。</b></p>
     *
     * <p>金型の活動記録側 {@code ActivityResultRepository#findPublicForSitemap} は
     * <b>番兵方式</b>（実在しない ID を入れる）だが、あちらは<b>チームと組織の 2 集合を
     * 1 本の SQL に渡す</b>ため、片方だけが空という状況が普通に起きて早期 return できない。
     * 本メソッドは集合を 1 つしか取らないので早期 return で足りる。
     * <b>流儀の違いは意図的であり、番兵方式へ書き戻さないこと</b>
     * （番兵を渡すと早期 return が死に、SQL は必ず 0 件を返すのに
     * 「動いているように見える」状態になる）。</p>
     *
     * @param publicTeamIds 公開チームの ID 集合（<b>空にしないこと</b>。理由と回避方式は上記参照）
     * @return 親チームが公開である PUBLIC + PUBLISHED の投稿（全件）
     */
    @Query("SELECT bp FROM BlogPostEntity bp "
            + "WHERE bp.teamId IN :publicTeamIds "
            + "AND bp.visibility = com.mannschaft.app.cms.Visibility.PUBLIC "
            + "AND bp.status = com.mannschaft.app.cms.PostStatus.PUBLISHED "
            + "AND bp.publicVisible = true "
            + "ORDER BY bp.teamId ASC, bp.id ASC")
    List<BlogPostEntity> findAllPublicPostsByTeam(
            @Param("publicTeamIds") Collection<Long> publicTeamIds);

    /**
     * F19.1 Phase 3 sitemap.xml 用: <b>公開組織</b>配下の PUBLIC + PUBLISHED 投稿を全件取得する。
     *
     * <p>親スコープを絞る理由・空集合の扱い（<b>番兵値は使わず呼び出し元が早期 return する</b>）は
     * {@link #findAllPublicPostsByTeam(Collection)} と同一（チームを組織に読み替えること）。</p>
     *
     * <p>設計書: docs/features/F19.1_public_pages_identity_disclosure.md §9.2</p>
     *
     * @param publicOrganizationIds 公開組織の ID 集合（<b>空にしないこと</b>。理由と回避方式は上記参照）
     * @return 親組織が公開である PUBLIC + PUBLISHED の投稿（全件）
     */
    @Query("SELECT bp FROM BlogPostEntity bp "
            + "WHERE bp.organizationId IN :publicOrganizationIds "
            + "AND bp.visibility = com.mannschaft.app.cms.Visibility.PUBLIC "
            + "AND bp.status = com.mannschaft.app.cms.PostStatus.PUBLISHED "
            + "AND bp.publicVisible = true "
            + "ORDER BY bp.organizationId ASC, bp.id ASC")
    List<BlogPostEntity> findAllPublicPostsByOrganization(
            @Param("publicOrganizationIds") Collection<Long> publicOrganizationIds);

    // ========================================================================
    // F19.1 Phase 4: 公開検索用 lastPostDate 一括取得（N+1 防止）
    // ========================================================================

    /**
     * F19.1 Phase 4 公開チーム検索用: チーム ID 集合に対する最新投稿日時を一括取得する。
     *
     * <p>N+1 を防ぐために、チームのページ取得後に 1 本のクエリで全 lastPostDate を取得する。
     * 戻り値は {@code Object[]{teamId, maxCreatedAt}} の List。呼び出し側でマップに変換する。</p>
     *
     * <p>削除済み投稿は {@code @SQLRestriction} により自動除外される。</p>
     *
     * @param teamIds 対象チーム ID 集合（空の場合は空リストを返す）
     * @return チームごとの最新投稿日時（{@code [teamId, maxCreatedAt]} の形式）
     */
    @Query("""
            SELECT bp.teamId, MAX(bp.createdAt)
            FROM BlogPostEntity bp
            WHERE bp.teamId IN :teamIds
              AND bp.status = com.mannschaft.app.cms.PostStatus.PUBLISHED
              AND bp.visibility = com.mannschaft.app.cms.Visibility.PUBLIC
              AND bp.publicVisible = true
            GROUP BY bp.teamId
            """)
    List<Object[]> findMaxCreatedAtByTeamIdIn(@Param("teamIds") Collection<Long> teamIds);

    /**
     * 公開コメントの対象にできる記事か（CMP-261124-0159・F00 §20.5.3）。
     *
     * <p>{@code visibility = PUBLIC} かつ {@code status = PUBLISHED} かつ {@code public_visible = true} で未削除、
     * かつ非公開チーム（メンバー限定）のスコープの記事ではないこと。非公開チームの判定は
     * {@link #findPublicPostsByAuthorId} と同じ理由で、論理削除状態を問わず公開範囲だけで決まる SQL 断片で書く
     * （{@code TeamEntity} の {@code @SQLRestriction} で述語が反転して再公開されるのを防ぐ）。</p>
     * TODO: publicview → cms のクロスドメイン参照。将来はイベント駆動化候補。
     */
    @Query("SELECT COUNT(bp) > 0 FROM BlogPostEntity bp "
            + "WHERE bp.id = :postId "
            + "AND bp.visibility = com.mannschaft.app.cms.Visibility.PUBLIC "
            + "AND bp.status = com.mannschaft.app.cms.PostStatus.PUBLISHED "
            + "AND bp.publicVisible = true "
            + "AND (bp.teamId IS NULL OR cast(sql('(SELECT COUNT(*) FROM teams mt WHERE mt.id = ? AND mt.visibility = ''MEMBERS_AND_ABOVE'')', bp.teamId) as integer) = 0)")
    boolean isPubliclyCommentable(@Param("postId") Long postId);

    // ========================================================================
    // F19.1 Phase 6: 公開ユーザープロフィール — 著者単位の公開投稿一覧
    // 設計書: docs/features/F19.1_public_pages_identity_disclosure.md §6.6
    // ========================================================================

    /**
     * F19.1 Phase 6: 著者 ID に紐づく公開ブログ記事一覧を取得する。
     *
     * <p>条件:</p>
     * <ul>
     *   <li>{@code authorId} が一致する</li>
     *   <li>{@code visibility = PUBLIC} かつ {@code status = PUBLISHED}</li>
     *   <li>{@code public_visible = true}（F19.1 Phase 2 で追加されたフラグ）</li>
     *   <li>未削除（{@code @SQLRestriction} により自動適用）</li>
     * </ul>
     *
     * <p>チーム/組織スコープを問わず authorId で横断検索する。
     * TODO: publicview → cms のクロスドメイン参照。将来はイベント駆動化候補。</p>
     *
     * @param authorId 著者ユーザー ID
     * @param pageable ページネーション
     * @return 公開投稿ページ（作成日時 DESC）
     */
    @Query("SELECT bp FROM BlogPostEntity bp "
            + "WHERE bp.authorId = :authorId "
            + "AND bp.visibility = com.mannschaft.app.cms.Visibility.PUBLIC "
            + "AND bp.status = com.mannschaft.app.cms.PostStatus.PUBLISHED "
            + "AND bp.publicVisible = true "
            // CMP-261124-0159: 非公開チーム（メンバー限定）のスコープの投稿は公開プロフィールに出さない（F00 §20.5.3）
            // TeamEntity は @SQLRestriction("deleted_at IS NULL") で論理削除済みの行を JPQL のサブクエリからも隠すため、
            // TeamEntity で書くと非公開チームを論理削除した瞬間に述語が反転して再公開される。削除状態を問わず公開範囲だけで
            // 判定するよう、teams を直接引く SQL 断片（Hibernate の sql() 関数）で書く（MembersOnlyTeamQuery と同じ意味）。
            + "AND (bp.teamId IS NULL OR cast(sql('(SELECT COUNT(*) FROM teams mt WHERE mt.id = ? AND mt.visibility = ''MEMBERS_AND_ABOVE'')', bp.teamId) as integer) = 0) "
            + "ORDER BY bp.createdAt DESC, bp.id DESC")
    Page<BlogPostEntity> findPublicPostsByAuthorId(@Param("authorId") Long authorId, Pageable pageable);

    /**
     * F19.1 Phase 4 公開組織検索用: 組織 ID 集合に対する最新投稿日時を一括取得する。
     *
     * <p>N+1 を防ぐために、組織のページ取得後に 1 本のクエリで全 lastPostDate を取得する。
     * 戻り値は {@code Object[]{organizationId, maxCreatedAt}} の List。呼び出し側でマップに変換する。</p>
     *
     * <p>削除済み投稿は {@code @SQLRestriction} により自動除外される。</p>
     *
     * @param organizationIds 対象組織 ID 集合（空の場合は空リストを返す）
     * @return 組織ごとの最新投稿日時（{@code [organizationId, maxCreatedAt]} の形式）
     */
    @Query("""
            SELECT bp.organizationId, MAX(bp.createdAt)
            FROM BlogPostEntity bp
            WHERE bp.organizationId IN :organizationIds
              AND bp.status = com.mannschaft.app.cms.PostStatus.PUBLISHED
              AND bp.visibility = com.mannschaft.app.cms.Visibility.PUBLIC
              AND bp.publicVisible = true
            GROUP BY bp.organizationId
            """)
    List<Object[]> findMaxCreatedAtByOrganizationIdIn(@Param("organizationIds") Collection<Long> organizationIds);

    /**
     * 再申請の承認で写しの本名の写し {@code author_real_name_snapshot} を取り直す（CMP-261207-0834・CMP-261217-1530）。
     *
     * <p>この列はエンティティで {@code updatable = false}（退会の匿名化の後に古いエンティティの保存で本名を書き戻さない
     * ため）なので、正規に取り直す唯一の経路としてここで明示的に書く。写しの行ロック
     * （{@link #findLiveTeamCopyForUpdate} 等）を取った取引の中で呼ぶこと。永続化文脈はクリアしない
     * （呼出元が同じ取引で申請行などを続けて保存するため）。</p>
     *
     * @return 更新した行数
     */
    @Modifying(flushAutomatically = true)
    @Query(value = "UPDATE blog_posts SET author_real_name_snapshot = :snapshot WHERE id = :id", nativeQuery = true)
    int replaceAuthorRealNameSnapshot(@Param("id") Long id, @Param("snapshot") String snapshot);

    /**
     * 退会者（30日後の完全削除）の本名の写し {@code author_real_name_snapshot} を匿名表示名へ上書きする（CMP-261217-1530）。
     *
     * <p>公開写し・チーム／組織の直接投稿・論理削除済みの行を含めるためネイティブ SQL にする（JPQL では
     * {@code @SQLRestriction} で論理削除行が落ちる）。{@code author_id}（孤児IDのまま残す）と {@code version} は変えず、
     * {@code updated_at} も据え置く。呼出元と同一トランザクションで実行すること。</p>
     *
     * @return 上書きした行数
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "UPDATE blog_posts SET author_real_name_snapshot = :anonymousName, updated_at = updated_at "
            + "WHERE author_id = :userId AND author_real_name_snapshot IS NOT NULL", nativeQuery = true)
    int anonymizeAuthorRealNameSnapshot(@Param("userId") Long userId, @Param("anonymousName") String anonymousName);
}
