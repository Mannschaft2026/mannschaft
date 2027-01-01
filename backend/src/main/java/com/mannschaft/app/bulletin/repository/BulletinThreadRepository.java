package com.mannschaft.app.bulletin.repository;

import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.visibility.BulletinThreadVisibilityProjection;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 掲示板スレッドリポジトリ。
 */
public interface BulletinThreadRepository extends JpaRepository<BulletinThreadEntity, Long> {

    /**
     * 論理削除済みを含めてスレッドを引く（CMP-261216-0925）。添付の作成者本人は、親が削除済みでも自分の添付を
     * 削除できるため、親のスコープ（使用量の戻し先）を解決するのにだけ使う。
     */
    @Query(value = "SELECT * FROM bulletin_threads WHERE id = :id", nativeQuery = true)
    Optional<BulletinThreadEntity> findByIdIncludingDeleted(@Param("id") Long id);

    String SEARCH_QUERY = "SELECT t.* FROM bulletin_threads t WHERE t.deleted_at IS NULL AND t.scope_type = :scopeType AND t.scope_id = :scopeId AND MATCH(t.title, t.body) AGAINST(:keyword IN BOOLEAN MODE)";
    String SEARCH_COUNT_QUERY = "SELECT COUNT(*) FROM bulletin_threads t WHERE t.deleted_at IS NULL AND t.scope_type = :scopeType AND t.scope_id = :scopeId AND MATCH(t.title, t.body) AGAINST(:keyword IN BOOLEAN MODE)";

    /**
     * 「下書きのまま削除されたアンケート」の定義（件数サブクエリ。{@code surveys} の行が該当すれば 1、しなければ 0）。
     * 下の {@link #NOT_DELETED_SURVEY_DRAFT_JPQL} と {@link #NOT_DELETED_SURVEY_DRAFT_SQL} だけが使う。
     * {@code status} の値と {@code id} を続けて組み立てる。
     */
    String DELETED_SURVEY_DRAFT_COUNT_STATUS =
            "(SELECT COUNT(*) FROM surveys dsv WHERE dsv.deleted_at IS NOT NULL AND dsv.status = ";
    /** {@link #DELETED_SURVEY_DRAFT_COUNT_STATUS} の続き（このあとに親アンケート ID と閉じ括弧を置く）。 */
    String DELETED_SURVEY_DRAFT_COUNT_ID = " AND dsv.id = ";

    /**
     * 親のアンケートが下書きのまま削除されたスレッドを、<b>閲覧者によらず</b>除外する述語（JPQL・別名 {@code t}。F05.1 §6.10）。
     *
     * <p>公開後に削除されたアンケートのスレッドは除外しない（スレッドは残して見せる）。{@code SurveyEntity} は
     * {@code @SQLRestriction} で削除済みの行が常に外れ、JPQL の条件では削除済みの親を読めないため、
     * {@code sql()} で表を直接読む。</p>
     */
    String NOT_DELETED_SURVEY_DRAFT_JPQL = " AND NOT (t.sourceType = 'SURVEY' AND cast(sql('"
            + DELETED_SURVEY_DRAFT_COUNT_STATUS + "?" + DELETED_SURVEY_DRAFT_COUNT_ID
            + "?)', 'DRAFT', t.sourceId) as integer) > 0)";

    /** {@link #NOT_DELETED_SURVEY_DRAFT_JPQL} のネイティブ SQL 版（別名 {@code t}）。 */
    String NOT_DELETED_SURVEY_DRAFT_SQL = " AND NOT (t.source_type = 'SURVEY' AND "
            + DELETED_SURVEY_DRAFT_COUNT_STATUS + "'DRAFT'" + DELETED_SURVEY_DRAFT_COUNT_ID + "t.source_id) > 0)";

    /**
     * 親のアンケートが「閲覧者から見て隠れる下書き」であるスレッドを除外する述語（JPQL・別名 {@code t}）。
     *
     * <p>下書きのまま削除されたアンケートのスレッドは、作成者・管理権限者を含む全員から除く
     * （{@link #NOT_DELETED_SURVEY_DRAFT_JPQL}。本述語に含む）。以下は削除されていない下書きの扱い。</p>
     *
     * <p>CMP-261126-2258（MC-261201-1917 論点1 (a)・論点3）: アンケートが下書きの間に生成された専用スレッドは削除せず残すが、
     * 親が下書きの間は<b>作成者本人と管理権限者以外</b>の一覧・検索・詳細・返信から隠す。親が公開されれば
     * 述語が偽になり自動的に見える。除外は DB クエリ側で行うためページング総数も正しく、追加クエリは増えない。</p>
     *
     * <p>掲示板 Repository が survey の表を読むが、DB 側で除外しないと総数がずれる（AC-7）ため、読み取り専用の
     * サブクエリに限って許容する。{@code :viewerId} は未認証なら {@code -1} を渡す
     * （{@code BulletinSurveyDraftGate#viewerParam}）。{@code :manageScopeIds} は<b>閲覧者が管理権限を持つ</b>
     * （ADMIN / MANAGE_SURVEYS 保有 DEPUTY_ADMIN）スレッドのスコープ ID の集合で、呼び出し側が
     * {@code BulletinSurveyDraftGate#manageScopeIds} でクエリごとに一度だけ解決する（空なら番兵 {@code -1}。
     * 本クエリは {@code t.scopeType} を別途固定している前提で、スレッドのスコープ ID だけを照合する）。</p>
     */
    String NOT_HIDDEN_SURVEY_DRAFT_JPQL = " AND NOT (t.sourceType = 'SURVEY' AND t.scopeId NOT IN :manageScopeIds AND EXISTS ("
            + "SELECT 1 FROM SurveyEntity sv WHERE sv.id = t.sourceId"
            + " AND sv.status = com.mannschaft.app.survey.SurveyStatus.DRAFT"
            + " AND (sv.createdBy IS NULL OR sv.createdBy <> :viewerId)))"
            + NOT_DELETED_SURVEY_DRAFT_JPQL;

    /** {@link #NOT_HIDDEN_SURVEY_DRAFT_JPQL} のネイティブ SQL 版（別名 {@code t}・{@code :viewerId}）。 */
    String NOT_HIDDEN_SURVEY_DRAFT_SQL = " AND NOT (t.source_type = 'SURVEY' AND t.scope_id NOT IN (:manageScopeIds)"
            + " AND EXISTS ("
            + "SELECT 1 FROM surveys sv WHERE sv.id = t.source_id AND sv.deleted_at IS NULL"
            + " AND sv.status = 'DRAFT' AND (sv.created_by IS NULL OR sv.created_by <> :viewerId)))"
            + NOT_DELETED_SURVEY_DRAFT_SQL;

    /**
     * {@link #NOT_HIDDEN_SURVEY_DRAFT_SQL} の、チーム・組織の複数スコープを横断する検索用（別名 {@code t}）。
     * スコープ種別ごとに管理スコープ（{@code :manageTeamIds} / {@code :manageOrgIds}）を照合する。
     */
    String NOT_HIDDEN_SURVEY_DRAFT_MULTI_SCOPE_SQL = " AND NOT (t.source_type = 'SURVEY'"
            + " AND NOT ((t.scope_type = 'TEAM' AND t.scope_id IN (:manageTeamIds))"
            + " OR (t.scope_type = 'ORGANIZATION' AND t.scope_id IN (:manageOrgIds)))"
            + " AND EXISTS ("
            + "SELECT 1 FROM surveys sv WHERE sv.id = t.source_id AND sv.deleted_at IS NULL"
            + " AND sv.status = 'DRAFT' AND (sv.created_by IS NULL OR sv.created_by <> :viewerId)))"
            + NOT_DELETED_SURVEY_DRAFT_SQL;

    /**
     * 指定アンケートが「閲覧者以外が作成した下書き」または「下書きのまま削除されたもの」なら、
     * {@code [スコープ種別, スコープ ID, 削除済みなら 1・未削除なら 0]} を返す（空 = 隠す対象でない）。
     * 詳細・返信・リアクション等の単件ガード用。削除済みなら誰にも見せず、未削除なら管理権限者か否かを
     * 呼び出し側がスコープに対して判定する。{@code SurveyEntity} は削除済みの行を読めないためネイティブ SQL で読む。
     */
    @Query(value = "SELECT sv.scope_type, sv.scope_id, CASE WHEN sv.deleted_at IS NULL THEN 0 ELSE 1 END"
            + " FROM surveys sv WHERE sv.id = :surveyId AND sv.status = 'DRAFT'"
            + " AND (sv.deleted_at IS NOT NULL OR sv.created_by IS NULL OR sv.created_by <> :viewerId)",
            nativeQuery = true)
    List<Object[]> findHideableDraftSurvey(@Param("surveyId") Long surveyId, @Param("viewerId") Long viewerId);

    /**
     * 指定スレッドのうち、アンケートの専用スレッド（{@code source_type = 'SURVEY'}）の
     * {@code [スレッド ID, 親アンケート ID]} を返す（お知らせの元公開判定用。ALIC-1）。論理削除済みのスレッドは含まない。
     */
    @Query("SELECT t.id, t.sourceId FROM BulletinThreadEntity t WHERE t.id IN :threadIds"
            + " AND t.sourceType = 'SURVEY' AND t.sourceId IS NOT NULL")
    List<Object[]> findSurveySourceIdsByIdIn(@Param("threadIds") Collection<Long> threadIds);

    /** スコープごとのスレッドをページング取得する。親が隠れる下書きのスレッドは除く（ピン留め優先→更新日時降順）。 */
    @Query("SELECT t FROM BulletinThreadEntity t WHERE t.scopeType = :scopeType AND t.scopeId = :scopeId"
            + NOT_HIDDEN_SURVEY_DRAFT_JPQL + " ORDER BY t.isPinned DESC, t.updatedAt DESC")
    Page<BulletinThreadEntity> findVisibleByScope(
            @Param("scopeType") ScopeType scopeType, @Param("scopeId") Long scopeId,
            @Param("viewerId") Long viewerId, @Param("manageScopeIds") Collection<Long> manageScopeIds,
            Pageable pageable);

    /** スコープ + カテゴリ指定のスレッドをページング取得する。親が隠れる下書きのスレッドは除く。 */
    @Query("SELECT t FROM BulletinThreadEntity t WHERE t.scopeType = :scopeType AND t.scopeId = :scopeId"
            + " AND t.categoryId = :categoryId" + NOT_HIDDEN_SURVEY_DRAFT_JPQL
            + " ORDER BY t.isPinned DESC, t.updatedAt DESC")
    Page<BulletinThreadEntity> findVisibleByScopeAndCategory(
            @Param("scopeType") ScopeType scopeType, @Param("scopeId") Long scopeId,
            @Param("categoryId") Long categoryId, @Param("viewerId") Long viewerId,
            @Param("manageScopeIds") Collection<Long> manageScopeIds, Pageable pageable);

    /** 全保管庫スレッド一覧。親が隠れる下書きのスレッドは除く。 */
    @Query("SELECT t FROM BulletinThreadEntity t WHERE t.scopeType = :scopeType AND t.scopeId = :scopeId"
            + " AND t.isArchived = TRUE" + NOT_HIDDEN_SURVEY_DRAFT_JPQL)
    Page<BulletinThreadEntity> findVisibleArchived(
            @Param("scopeType") ScopeType scopeType, @Param("scopeId") Long scopeId,
            @Param("viewerId") Long viewerId, @Param("manageScopeIds") Collection<Long> manageScopeIds,
            Pageable pageable);

    /** 指定フォルダ直下のアーカイブ済みスレッド一覧。親が隠れる下書きのスレッドは除く。 */
    @Query("SELECT t FROM BulletinThreadEntity t WHERE t.scopeType = :scopeType AND t.scopeId = :scopeId"
            + " AND t.isArchived = TRUE AND t.archiveFolderId = :folderId" + NOT_HIDDEN_SURVEY_DRAFT_JPQL)
    Page<BulletinThreadEntity> findVisibleArchivedInFolder(
            @Param("scopeType") ScopeType scopeType, @Param("scopeId") Long scopeId,
            @Param("folderId") UUID folderId, @Param("viewerId") Long viewerId,
            @Param("manageScopeIds") Collection<Long> manageScopeIds, Pageable pageable);

    /** 保管庫直下（未分類）のアーカイブ済みスレッド一覧。親が隠れる下書きのスレッドは除く。 */
    @Query("SELECT t FROM BulletinThreadEntity t WHERE t.scopeType = :scopeType AND t.scopeId = :scopeId"
            + " AND t.isArchived = TRUE AND t.archiveFolderId IS NULL" + NOT_HIDDEN_SURVEY_DRAFT_JPQL)
    Page<BulletinThreadEntity> findVisibleArchivedUnfiled(
            @Param("scopeType") ScopeType scopeType, @Param("scopeId") Long scopeId,
            @Param("viewerId") Long viewerId, @Param("manageScopeIds") Collection<Long> manageScopeIds,
            Pageable pageable);

    /** 複数スコープのスレッド ID（未読集計用）。親が隠れる下書きのスレッドは除く。 */
    @Query("SELECT t.id FROM BulletinThreadEntity t WHERE t.scopeType = :scopeType AND t.scopeId IN :scopeIds"
            + NOT_HIDDEN_SURVEY_DRAFT_JPQL)
    List<Long> findVisibleIdsByScopeTypeAndScopeIdIn(
            @Param("scopeType") ScopeType scopeType, @Param("scopeIds") Collection<Long> scopeIds,
            @Param("viewerId") Long viewerId, @Param("manageScopeIds") Collection<Long> manageScopeIds);

    /** 全文検索でスレッドを取得する。親が隠れる下書きのスレッドは除く。 */
    @Query(value = SEARCH_QUERY + NOT_HIDDEN_SURVEY_DRAFT_SQL,
            countQuery = SEARCH_COUNT_QUERY + NOT_HIDDEN_SURVEY_DRAFT_SQL, nativeQuery = true)
    Page<BulletinThreadEntity> searchVisibleByKeyword(
            @Param("scopeType") String scopeType,
            @Param("scopeId") Long scopeId,
            @Param("keyword") String keyword,
            @Param("viewerId") Long viewerId,
            @Param("manageScopeIds") Collection<Long> manageScopeIds,
            Pageable pageable);

    /**
     * スコープごとのスレッドをページング取得する（ピン留め優先→更新日時降順）。
     */
    Page<BulletinThreadEntity> findByScopeTypeAndScopeIdOrderByIsPinnedDescUpdatedAtDesc(
            ScopeType scopeType, Long scopeId, Pageable pageable);

    /**
     * スコープ + カテゴリ指定でスレッドをページング取得する（ピン留め優先→更新日時降順）。
     *
     * <p><b>必ずスコープ条件を伴うこと。</b> 以前は {@code findByCategoryIdOrderByIsPinnedDescUpdatedAtDesc}
     * という categoryId 単独の finder だったため、自スコープの URL に他スコープの categoryId を
     * 差し込むだけで他テナントのスレッド本文が読めた（越境 BOLA・read）。呼び出し側の
     * 帰属検証（{@code BulletinCategoryService#findCategoryOrThrow}）と併せて塞ぐ。</p>
     *
     * <p><b>分離できるスコープの範囲</b>: {@code scope_type + scope_id} による分離であるため、
     * {@code TEAM} / {@code ORGANIZATION} / {@code PERSONAL} を相互に分離する。
     * 村スコープは {@code scope_id} が一律 {@code 0} で村ごとの区別が付かないため本メソッドでは分離できない。
     * 村は {@link #findByScopeVillageIdAndCategoryIdOrderByIsPinnedDescUpdatedAtDesc} を使うこと。</p>
     */
    Page<BulletinThreadEntity> findByScopeTypeAndScopeIdAndCategoryIdOrderByIsPinnedDescUpdatedAtDesc(
            ScopeType scopeType, Long scopeId, Long categoryId, Pageable pageable);

    /**
     * IDとスコープでスレッドを取得する。
     */
    Optional<BulletinThreadEntity> findByIdAndScopeTypeAndScopeId(Long id, ScopeType scopeType, Long scopeId);

    /**
     * 同一スコープ種別の複数スコープ ID に属するスレッド ID を 1 クエリで一括取得する（N+1 解消用）。
     *
     * <p>個人ダッシュボードの掲示板未読集計は、所属チーム数 N に対して
     * {@code findByScopeTypeAndScopeIdOrderByIsPinnedDescUpdatedAtDesc} を N 回呼び、
     * さらに各スレッドごとに既読判定を発行していた（最悪 N(M+1) クエリ）。本メソッドで
     * 対象スレッド ID を 1 クエリにまとめ、{@code BulletinReadStatusRepository#findReadThreadIds}
     * と組み合わせて 2 クエリに圧縮する。論理削除済みは Entity の {@code @SQLRestriction} で自動除外される。</p>
     *
     * <p>呼び出し側は {@code scopeIds} が空の場合に本メソッドを呼ばないこと（{@code IN ()} 非発行）。</p>
     *
     * @param scopeType スコープ種別（例: {@link ScopeType#TEAM}）
     * @param scopeIds  対象スコープ ID 集合（空集合で呼ばないこと）
     * @return 対象スレッド ID のリスト（順序保証なし）
     */
    @Query("SELECT t.id FROM BulletinThreadEntity t "
            + "WHERE t.scopeType = :scopeType AND t.scopeId IN :scopeIds")
    List<Long> findIdsByScopeTypeAndScopeIdIn(
            @Param("scopeType") ScopeType scopeType, @Param("scopeIds") Collection<Long> scopeIds);

    /**
     * 同一スコープ種別の複数スコープについて、スコープごとの先頭 {@code perScopeLimit} 件
     * （ピン留め優先 → 更新日時降順）のうち、指定ユーザーが未読のスレッド数を 1 クエリで数える（N+1 解消用）。
     *
     * <p>個人ダッシュボードの未読スレッド集計は、所属チームごとに
     * {@link #findByScopeTypeAndScopeIdOrderByIsPinnedDescUpdatedAtDesc}（先頭 100 件）を呼び、
     * さらにスレッドごとに既読判定を発行していた（所属チーム数 × スレッド数のクエリ）。
     * 「スコープごとの先頭 N 件だけを数える」意味を保つため、ROW_NUMBER でスコープ内順位を付けて絞る。
     * 同順位の並びは修正前は不定だったため、決定的になるよう {@code id DESC} を最後に置く。</p>
     *
     * <p>native クエリには {@code @SQLRestriction} が効かないため {@code deleted_at IS NULL} を明示する。
     * 呼び出し側は {@code scopeIds} が空の場合に本メソッドを呼ばないこと（{@code IN ()} 非発行）。</p>
     *
     * @param scopeType     スコープ種別名（例: {@code "TEAM"}）
     * @param scopeIds      対象スコープ ID 集合（空集合で呼ばないこと）
     * @param perScopeLimit スコープごとの走査上限
     * @param viewerId      閲覧者（既読判定と、親が隠れる下書きのスレッドの除外に使う）
     * @return 未読スレッド数
     */
    @Query(value = "SELECT COUNT(*) FROM ( "
            + "  SELECT t.id, ROW_NUMBER() OVER ( "
            + "    PARTITION BY t.scope_id ORDER BY t.is_pinned DESC, t.updated_at DESC, t.id DESC) AS rn "
            + "  FROM bulletin_threads t "
            + "  WHERE t.deleted_at IS NULL AND t.scope_type = :scopeType AND t.scope_id IN (:scopeIds) "
            + NOT_HIDDEN_SURVEY_DRAFT_SQL
            + ") ranked "
            + "WHERE ranked.rn <= :perScopeLimit "
            + "AND NOT EXISTS (SELECT 1 FROM bulletin_read_status r "
            + "                WHERE r.thread_id = ranked.id AND r.user_id = :viewerId)",
            nativeQuery = true)
    long countUnreadInTopThreadsPerScope(
            @Param("scopeType") String scopeType,
            @Param("scopeIds") Collection<Long> scopeIds,
            @Param("perScopeLimit") int perScopeLimit,
            @Param("viewerId") Long viewerId,
            @Param("manageScopeIds") Collection<Long> manageScopeIds);

    /** 未削除スレッドの既読数と更新日時を一括更新する。空集合では呼ばない。 */
    @Modifying(flushAutomatically = true)
    @Query("UPDATE BulletinThreadEntity t SET t.readCount = t.readCount + 1, t.updatedAt = :updatedAt "
            + "WHERE t.id IN :ids AND t.deletedAt IS NULL")
    int incrementReadCounts(@Param("ids") Collection<Long> ids,
                            @Param("updatedAt") java.time.LocalDateTime updatedAt);

    /**
     * 村スコープ内の全スレッド ID を取得する（一括既読の対象抽出用）。
     *
     * <p>{@link #findVisibleIdsByScopeTypeAndScopeIdIn} の村スコープ対称メソッド（村スコープにアンケート専用スレッドは無い）。</p>
     */
    @Query("SELECT t.id FROM BulletinThreadEntity t WHERE t.scopeVillageId = :villageId")
    List<Long> findIdsByScopeVillageId(@Param("villageId") UUID villageId);

    /**
     * 全文検索でスレッドを取得する。
     */
    @Query(value = SEARCH_QUERY, countQuery = SEARCH_COUNT_QUERY, nativeQuery = true)
    Page<BulletinThreadEntity> searchByKeyword(
            @Param("scopeType") String scopeType,
            @Param("scopeId") Long scopeId,
            @Param("keyword") String keyword,
            Pageable pageable);

    /**
     * スコープ内のピン留めスレッド一覧を取得する。
     */
    List<BulletinThreadEntity> findByScopeTypeAndScopeIdAndIsPinnedTrueOrderByUpdatedAtDesc(
            ScopeType scopeType, Long scopeId);

    /**
     * カテゴリに属するスレッド数を取得する。
     */
    long countByCategoryId(Long categoryId);

    // ====================================================================
    // F05.1 保管庫フォルダ — アーカイブ済みスレッドの取得・集計・退避
    // ====================================================================

    /**
     * 保管庫直下（未分類）スレッド数。{@code archive_folder_id IS NULL かつ is_archived = TRUE}。
     * 親が隠れる下書きのスレッドは数えない（一覧 {@link #findVisibleArchivedUnfiled} と同じ母集団。CMP-261126-2258）。
     */
    @Query("SELECT COUNT(t) FROM BulletinThreadEntity t WHERE t.scopeType = :scopeType AND t.scopeId = :scopeId"
            + " AND t.isArchived = TRUE AND t.archiveFolderId IS NULL" + NOT_HIDDEN_SURVEY_DRAFT_JPQL)
    long countVisibleArchivedUnfiled(
            @Param("scopeType") ScopeType scopeType, @Param("scopeId") Long scopeId,
            @Param("viewerId") Long viewerId, @Param("manageScopeIds") Collection<Long> manageScopeIds);

    /**
     * フォルダ別のアーカイブ済みスレッド数を一括集計する（ツリーの threadCount 算出・1 クエリ）。
     * 親が隠れる下書きのスレッドは数えない（一覧 {@link #findVisibleArchivedInFolder} と同じ母集団。CMP-261126-2258）。
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープ ID
     * @return {@code [archive_folder_id(UUID), count(Long)]} の配列リスト（archive_folder_id 非 NULL のみ）
     */
    @Query("SELECT t.archiveFolderId, COUNT(t) FROM BulletinThreadEntity t "
            + "WHERE t.scopeType = :scopeType AND t.scopeId = :scopeId "
            + "AND t.isArchived = TRUE AND t.archiveFolderId IS NOT NULL"
            + NOT_HIDDEN_SURVEY_DRAFT_JPQL
            + " GROUP BY t.archiveFolderId")
    List<Object[]> countVisibleArchivedThreadsByFolder(
            @Param("scopeType") ScopeType scopeType, @Param("scopeId") Long scopeId,
            @Param("viewerId") Long viewerId, @Param("manageScopeIds") Collection<Long> manageScopeIds);

    /**
     * 指定フォルダ直下のアーカイブ済みスレッド一覧（保管庫ビュー）。
     */
    Page<BulletinThreadEntity> findByScopeTypeAndScopeIdAndIsArchivedTrueAndArchiveFolderId(
            ScopeType scopeType, Long scopeId, UUID archiveFolderId, Pageable pageable);

    /**
     * 保管庫直下（未分類）のアーカイブ済みスレッド一覧。
     */
    Page<BulletinThreadEntity> findByScopeTypeAndScopeIdAndIsArchivedTrueAndArchiveFolderIdIsNull(
            ScopeType scopeType, Long scopeId, Pageable pageable);

    /**
     * 全保管庫スレッド一覧（フォルダ問わず is_archived = TRUE 全件。folder_id=all）。
     */
    Page<BulletinThreadEntity> findByScopeTypeAndScopeIdAndIsArchivedTrue(
            ScopeType scopeType, Long scopeId, Pageable pageable);

    /**
     * フォルダ削除時の退避: 指定フォルダ直下のアーカイブ済みスレッドの archive_folder_id を NULL（保管庫直下）に退避する。
     *
     * <p>{@code is_archived = TRUE} は維持（スレッド自体は削除しない。設計書 §5 退避ロジック）。</p>
     *
     * @param archiveFolderId 削除対象フォルダ ID
     * @return 退避したスレッド件数
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE BulletinThreadEntity t SET t.archiveFolderId = NULL "
            + "WHERE t.archiveFolderId = :archiveFolderId AND t.deletedAt IS NULL")
    int bulkClearArchiveFolderId(@Param("archiveFolderId") UUID archiveFolderId);

    /**
     * 指定カテゴリ配下の未削除スレッドを一括で未分類（category_id = NULL）に更新する。
     *
     * <p>設計書 F05.1 §5 に従い、カテゴリ削除時に配下スレッドを巻き添え削除せず
     * 「未分類」として残すための処理。論理削除でも物理削除（FK ON DELETE SET NULL）でも
     * スレッド自体は保持される。</p>
     *
     * @param categoryId 削除対象カテゴリ ID
     * @return 未分類化したスレッド件数
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE BulletinThreadEntity t SET t.categoryId = NULL "
            + "WHERE t.categoryId = :categoryId AND t.deletedAt IS NULL")
    int bulkSetCategoryIdNullByCategoryId(@Param("categoryId") Long categoryId);

    /**
     * F00 共通可視性基盤 — {@link BulletinThreadVisibilityProjection} を 1 SQL でバルク取得する。
     *
     * <p>設計書: {@code docs/features/F00_content_visibility_resolver.md}
     * §4.6 / §6.3.2 工程 6 / §12.3.1（visibility 概念新設機能の最小実装）。</p>
     *
     * <p>{@code BulletinThreadEntity} の {@code @SQLRestriction("deleted_at IS NULL")} により
     * 論理削除済の行は自動的に除外されるため、明示の WHERE 句は不要。
     * 本メソッドは Resolver の {@code AbstractContentVisibilityResolver#loadProjections} から
     * のみ呼ばれ、戻り値の順序は保証しない。</p>
     *
     * <p>scopeType は {@link ScopeType} の {@code .name()} 文字列をそのまま返す。
     * {@code "PERSONAL"} は基底クラスの MEMBERS_ONLY 評価でメンバー判定に hit せず
     * fail-closed となる（§12.3.1 最小実装の安全側挙動）。</p>
     *
     * <p>親アンケートが下書きのまま削除されたスレッドは誰にも見せないため、不在と同じく返さない（F05.1 §6.10）。</p>
     *
     * @param ids 取得対象 bulletin_thread_id 集合（空の場合は空 List を返す）
     * @return 実存する bulletin_threads の Projection リスト
     */
    @Query("""
            SELECT new com.mannschaft.app.bulletin.visibility.BulletinThreadVisibilityProjection(
                t.id,
                CASE
                    WHEN t.scopeType = com.mannschaft.app.bulletin.ScopeType.TEAM THEN 'TEAM'
                    WHEN t.scopeType = com.mannschaft.app.bulletin.ScopeType.ORGANIZATION THEN 'ORGANIZATION'
                    WHEN t.scopeType = com.mannschaft.app.bulletin.ScopeType.PERSONAL THEN 'PERSONAL'
                    ELSE NULL
                END,
                t.scopeId,
                t.authorId)
            FROM BulletinThreadEntity t
            WHERE t.id IN :ids AND t.deletedAt IS NULL
            """ + NOT_DELETED_SURVEY_DRAFT_JPQL)
    List<BulletinThreadVisibilityProjection> findVisibilityProjectionsByIdIn(
            @Param("ids") Collection<Long> ids);

    // ====================================================================
    // source_type / source_id による関連スレッド検索
    // ====================================================================

    /**
     * ソース種別・ソースIDからスレッドを取得する（アンケート・安否確認等のシステム連携用）。
     *
     * <p>{@code source_type} と {@code source_id} の組み合わせで識別する。
     * 例: {@code source_type="SURVEY"}, {@code source_id=surveyId}</p>
     */
    Optional<BulletinThreadEntity> findBySourceTypeAndSourceIdAndDeletedAtIsNull(String sourceType, Long sourceId);

    // ====================================================================
    // F17.1 Phase 1 — 村スコープ検索 / フィード（B10 担当範囲：読み取り専用）
    // ====================================================================

    /**
     * 村スコープのスレッドをページング取得する（ピン留め優先→更新日時降順）。
     *
     * <p>{@code findByScopeTypeAndScopeIdOrderByIsPinnedDescUpdatedAtDesc}（組織/チーム/個人版）の
     * 村スコープ対称メソッド。論理削除は Entity の {@code @SQLRestriction} により自動除外される。</p>
     */
    Page<BulletinThreadEntity> findByScopeVillageIdOrderByIsPinnedDescUpdatedAtDesc(
            UUID scopeVillageId, Pageable pageable);

    /**
     * 村スコープのスレッドをカテゴリ指定でページング取得する（ピン留め優先→更新日時降順）。
     */
    Page<BulletinThreadEntity> findByScopeVillageIdAndCategoryIdOrderByIsPinnedDescUpdatedAtDesc(
            UUID scopeVillageId, Long categoryId, Pageable pageable);

    /**
     * ID と村スコープでスレッドを取得する（詳細／更新／削除の所有確認用）。
     *
     * <p>{@code findByIdAndScopeTypeAndScopeId} の村スコープ対称メソッド。</p>
     */
    Optional<BulletinThreadEntity> findByIdAndScopeVillageId(Long id, UUID scopeVillageId);

    /**
     * 村スコープのスレッドを LIKE で部分一致検索する（F17.1 §4.12）。
     *
     * <p>{@code scope_village_id} 一致 + 未削除のみ。
     * FULLTEXT インデックスは title/body 用に既に貼られているが、
     * 村スコープ条件を満たした上で q を解釈する場合は LIKE で十分（Phase 1）。
     * 大量データになった場合は §4.12 で FULLTEXT クエリ化を検討する。</p>
     *
     * <p>Hibernate のディスクリミネータでは {@code scope_village_id} カラムを使う
     * （Entity のフィールド名 {@code scopeVillageId}）。</p>
     */
    @Query("""
            SELECT t FROM BulletinThreadEntity t
            WHERE t.scopeVillageId = :villageId
              AND t.deletedAt IS NULL
              AND (LOWER(t.title) LIKE LOWER(CONCAT('%', :q, '%'))
                   OR LOWER(t.body) LIKE LOWER(CONCAT('%', :q, '%')))
            ORDER BY t.createdAt DESC
            """)
    List<BulletinThreadEntity> searchByVillageIdAndKeyword(
            @Param("villageId") UUID villageId,
            @Param("q") String q,
            Pageable pageable);

    /** 村スコープのスレッド検索結果件数（ページャ用）。 */
    @Query("""
            SELECT COUNT(t) FROM BulletinThreadEntity t
            WHERE t.scopeVillageId = :villageId
              AND t.deletedAt IS NULL
              AND (LOWER(t.title) LIKE LOWER(CONCAT('%', :q, '%'))
                   OR LOWER(t.body) LIKE LOWER(CONCAT('%', :q, '%')))
            """)
    long countByVillageIdAndKeyword(
            @Param("villageId") UUID villageId,
            @Param("q") String q);

    /**
     * 村スコープの最新スレッド N 件を返す（F17.1 §4.13 ダッシュボード集約用）。
     */
    @Query("""
            SELECT t FROM BulletinThreadEntity t
            WHERE t.scopeVillageId = :villageId
              AND t.deletedAt IS NULL
            ORDER BY t.createdAt DESC
            """)
    List<BulletinThreadEntity> findLatestByVillageId(
            @Param("villageId") UUID villageId, Pageable pageable);

    /**
     * {@link #findLatestByVillageId} の村 ID 群版（ダッシュボード村フィードの N+1 解消用）。
     * 村ごとに最新 {@code perVillage} 件を window 関数で切り出す。native のため
     * {@code deleted_at IS NULL} を明示する。
     */
    @Query(value = """
            SELECT x.* FROM (
              SELECT t.*, ROW_NUMBER() OVER (
                       PARTITION BY t.scope_village_id ORDER BY t.created_at DESC, t.id DESC) AS rn
              FROM bulletin_threads t
              WHERE t.scope_village_id IN (:villageIds)
                AND t.deleted_at IS NULL
            ) x
            WHERE x.rn <= :perVillage
            ORDER BY x.created_at DESC, x.id DESC
            """, nativeQuery = true)
    List<BulletinThreadEntity> findLatestByVillageIds(
            @Param("villageIds") java.util.Collection<UUID> villageIds,
            @Param("perVillage") int perVillage);

    // ====================================================================
    // F17.1 Phase 3-β — 村史月次集計（村ドメインから read-only 呼出）
    // TODO: 将来は VillagePostCreatedEvent によるカウンタ非同期更新へ分離予定。
    // ====================================================================

    /**
     * 村スコープのスレッド件数を期間で集計する。
     *
     * @param villageId 村 ID
     * @param fromInclusive 期間開始（含む）
     * @param toExclusive   期間終了（含まない）
     */
    @Query("""
            SELECT COUNT(t) FROM BulletinThreadEntity t
            WHERE t.scopeVillageId = :villageId
              AND t.deletedAt IS NULL
              AND t.createdAt >= :fromInclusive
              AND t.createdAt <  :toExclusive
            """)
    long countByVillageIdAndCreatedAtBetween(
            @Param("villageId") UUID villageId,
            @Param("fromInclusive") java.time.LocalDateTime fromInclusive,
            @Param("toExclusive") java.time.LocalDateTime toExclusive);

    /**
     * 村スコープのスレッド title を期間内で全件返す（村史 TOP3 トピック抽出用）。
     *
     * <p>件数は通常月数百件程度を想定。万一爆発した場合は将来集計テーブル化する。</p>
     */
    @Query("""
            SELECT t.title FROM BulletinThreadEntity t
            WHERE t.scopeVillageId = :villageId
              AND t.deletedAt IS NULL
              AND t.createdAt >= :fromInclusive
              AND t.createdAt <  :toExclusive
            """)
    List<String> findTitlesByVillageIdAndCreatedAtBetween(
            @Param("villageId") UUID villageId,
            @Param("fromInclusive") java.time.LocalDateTime fromInclusive,
            @Param("toExclusive") java.time.LocalDateTime toExclusive);
}
