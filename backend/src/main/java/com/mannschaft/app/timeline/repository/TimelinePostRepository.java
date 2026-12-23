package com.mannschaft.app.timeline.repository;

import com.mannschaft.app.timeline.PostScopeType;
import com.mannschaft.app.timeline.entity.TimelinePostEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * タイムライン投稿リポジトリ。
 */
public interface TimelinePostRepository extends JpaRepository<TimelinePostEntity, Long> {

    /** 指定状態の未削除投稿が存在するか（{@code TimelinePostPublicationStatusService} 用）。 */
    boolean existsByIdAndStatus(Long id, com.mannschaft.app.timeline.PostStatus status);

    /** 指定 ID のうち、指定状態の未削除投稿の ID（{@code TimelinePostPublicationStatusService} の一括判定用）。 */
    @Query("SELECT p.id FROM TimelinePostEntity p WHERE p.id IN :ids AND p.status = :status")
    List<Long> findIdsByIdInAndStatus(@Param("ids") java.util.Collection<Long> ids,
                                      @Param("status") com.mannschaft.app.timeline.PostStatus status);

    /**
     * F06.4.1: 投稿が努力由来（対応表 {@code timeline_effort_sources} に行がある。取消済みを含む）か。
     * 通常操作の EFFORT_003 ガードと転送元の候補からの除外が使う（投稿の論理削除の有無は見ない）。
     *
     * @param postId 投稿 ID
     * @return 努力由来なら true
     */
    @Query("SELECT CASE WHEN COUNT(s) > 0 THEN true ELSE false END "
            + "FROM TimelineEffortSourceEntity s WHERE s.timelinePostId = :postId")
    boolean isEffortSource(@Param("postId") Long postId);

    /**
     * F17.2 Wave2 ①: 村行事のシステム自動投稿の冪等判定（設計書 §3.7）。
     *
     * <p>{@code (scope_village_id, system_post_type, source_event_uuid)} の存在チェックで、
     * EVENT_UPCOMING 等の繰り返しバッチが同一行事へ二重投稿しないことを機械的に保証する。
     * {@code @SQLRestriction("deleted_at IS NULL")} が効くため、生存する投稿のみを数える。</p>
     */
    boolean existsByScopeVillageIdAndSystemPostTypeAndSourceEventUuid(
            UUID scopeVillageId, String systemPostType, UUID sourceEventUuid);

    /**
     * F17.2 Wave2 ③: 指定 ID 群のうち<b>生存している</b>（削除されていない）VILLAGE 投稿を返す。
     *
     * <p>実況一覧・村史編纂で timeline {@code deleted_at} 済み投稿を除外するために使う（AC-17c）。
     * {@code @SQLRestriction} により削除済みは自動除外される。村スコープ一致も条件に含めて
     * 越境参照の取り違えを防ぐ。</p>
     */
    @Query("""
            SELECT p.id FROM TimelinePostEntity p
            WHERE p.id IN :ids
              AND p.scopeType = com.mannschaft.app.timeline.PostScopeType.VILLAGE
              AND p.scopeVillageId = :villageId
              AND p.status = com.mannschaft.app.timeline.PostStatus.PUBLISHED
            """)
    List<Long> findAliveVillagePostIds(@Param("ids") java.util.Collection<Long> ids,
                                       @Param("villageId") UUID villageId);

    /**
     * 認可根治 Wave3-B7-timeline（本丸）: 全文検索の可視 scope 絞り込み。
     *
     * <p>旧クエリは {@code MATCH(content) AGAINST} のみで scope 絞り込みが皆無だったため、
     * TEAM/ORGANIZATION/PERSONAL の全投稿がキーワード一致で横断ヒットしていた（本文漏洩・IDOR）。
     * 呼び出し元が可視な scope（PUBLIC 常時 + 所属 TEAM/ORGANIZATION + 自分の PERSONAL）に限定する。</p>
     *
     * <p><b>VILLAGE は意図的に対象外</b>: {@code scope_village_id} は {@code BINARY(16)} で
     * ネイティブ SQL の {@code IN} 束縛（Hibernate の UUID⇔バイト列変換の並び順に依存）は
     * 契約テストで裏取りできない状態での導入リスクが高いため、本 Wave では見送る
     * （fail-safe: 除外＝非表示であり漏洩方向には倒れない）。村タイムラインは
     * {@code VillageSearchService#searchByVillageIdAndKeyword}（JPQL・現役メンバー限定）で
     * 別途カバー済みのため、機能的な穴にはならない。</p>
     */
    String SEARCH_QUERY = "SELECT * FROM timeline_posts "
            + "WHERE MATCH(content) AGAINST(:keyword IN BOOLEAN MODE) "
            + "AND deleted_at IS NULL AND status = 'PUBLISHED' "
            + "AND ("
            + "  scope_type = 'PUBLIC'"
            + "  OR (scope_type = 'TEAM' AND scope_id IN (:teamIds))"
            + "  OR (scope_type = 'ORGANIZATION' AND scope_id IN (:orgIds))"
            // 配下配信: 距離1の祖先には CHILDREN/DESCENDANTS、距離2以上には DESCENDANTS のみ届く
            + "  OR (scope_type = 'ORGANIZATION' AND delivery_scope IN ('CHILDREN', 'DESCENDANTS')"
            + "      AND scope_id IN (:ancestorOrgIdsNear))"
            + "  OR (scope_type = 'ORGANIZATION' AND delivery_scope = 'DESCENDANTS'"
            + "      AND scope_id IN (:ancestorOrgIdsFar))"
            + "  OR (scope_type = 'PERSONAL' AND user_id = :userId)"
            + ") "
            + "ORDER BY created_at DESC LIMIT :limit";

    /**
     * スコープ別フィード（新着順）を取得する。
     */
    @Query("SELECT p FROM TimelinePostEntity p WHERE p.scopeType = :scopeType AND p.scopeId = :scopeId "
            + "AND p.parentId IS NULL AND p.status = 'PUBLISHED' ORDER BY p.createdAt DESC")
    List<TimelinePostEntity> findFeedByScopeType(
            @Param("scopeType") PostScopeType scopeType,
            @Param("scopeId") Long scopeId,
            Pageable pageable);

    /** スコープ別フィードの通常投稿を ID 降順のカーソルで取得する。 */
    @Query("""
            SELECT p FROM TimelinePostEntity p
            WHERE p.scopeType = :scopeType AND p.scopeId = :scopeId
              AND p.parentId IS NULL
              AND p.status = com.mannschaft.app.timeline.PostStatus.PUBLISHED
              AND p.isPinned = false
              AND (:cursor IS NULL OR p.id < :cursor)
            ORDER BY p.id DESC
            """)
    List<TimelinePostEntity> findFeedPageByScopeType(
            @Param("scopeType") PostScopeType scopeType,
            @Param("scopeId") Long scopeId,
            @Param("cursor") Long cursor,
            Pageable pageable);

    /**
     * 個人ダッシュボード集約タイムライン（マイフィード）を取得する。
     *
     * <p>ログインユーザーが現役所属する TEAM / ORGANIZATION の
     * タイムライン投稿を横断集約し、新しい順（{@code id} 降順）で返す。
     * timeline 投稿に可視性列は無く、所属スコープ一致＝可視であるため
     * サポーターもメンバーと完全同一の投稿が見える。VILLAGE の投稿は
     * {@link #findMyVillageFeed} で別途取得し、サービス層で同一の個人集約フィードへ併合する。</p>
     *
     * <p>カーソルページネーション（id キーセット）: {@code cursorId} が null の場合は
     * 先頭から、非 null の場合は {@code p.id < :cursorId} で続きを取得する。
     * {@code teamIds} / {@code orgIds} は呼び出し側で空にならないことを保証すること
     * （空の場合は JPQL の {@code IN ()} を避けるためダミー値を渡すか、そもそも呼ばない）。</p>
     *
     * <h3>配下配信（delivery_scope）</h3>
     * <p>上位組織が {@code CHILDREN} / {@code DESCENDANTS} で出した投稿は、直接所属していなくても
     * 配下の閲覧者に届く。届く範囲は<b>距離</b>（閲覧者の起点組織から投稿元組織まで親方向に何ホップか）で決まる:</p>
     * <ul>
     *   <li>{@code ancestorOrgIdsNear}（距離 1）… {@code CHILDREN} と {@code DESCENDANTS} の両方が届く</li>
     *   <li>{@code ancestorOrgIdsFar}（距離 2 以上）… {@code DESCENDANTS} のみが届く</li>
     * </ul>
     * <p>集合を距離別に 2 本へ割ることで、この区別を SQL 上で素直に表現している
     * （{@code TimelineDeliveryScopeResolver} が距離計算の唯一の正準実装）。</p>
     *
     * <p><b>述語は 3 本に分けたまま維持すること。統合してはならない</b>: 「直接所属なら DIRECT でも見える」と
     * 「祖先経由なら配信指定があるときだけ見える」は別の規則であり、1 本にまとめるとどちらかが必ず壊れる。</p>
     *
     * <h3>ミュート除外は必ず SQL 側で行う</h3>
     * <p>取得後にアプリ側で捨てると {@code limit} 件が目減りし、無限スクロールが早期終了・歯抜けになる
     * （同型の事故が {@code OrganizationHierarchyService#getChildren} で起きて根治済み）。よって
     * {@code NOT IN} を WHERE に降ろす。ミュートは<b>認可ではなく表示設定</b>なので本クエリ限定であり、
     * 詳細取得（{@code TimelinePostVisibilityAccessGuard}）・検索には適用しない。</p>
     *
     * <h3>空集合のダミー値は IN と NOT IN で意味が反転する</h3>
     * <p>scope ID は常に正の値なので、{@code -1L} を渡したときの効果は次のとおり:</p>
     * <ul>
     *   <li>{@code IN (-1)} … 1 件もマッチしない＝当該 OR 条件が無効化される（＝対象なし）</li>
     *   <li>{@code NOT IN (-1)} … 全件マッチする＝除外が働かない（＝ミュートなし）</li>
     * </ul>
     * <p>取り違えると「全件消える」か「全件通る」に倒れる。呼び出し側は用途に応じて使い分けること。</p>
     *
     * @param teamIds            集約対象チーム scopeId 一覧（非空）
     * @param orgIds             集約対象組織 scopeId 一覧（非空）
     * @param ancestorOrgIdsNear 距離 1 の祖先組織 ID 一覧（非空・空なら {@code -1L}）
     * @param ancestorOrgIdsFar  距離 2 以上の祖先組織 ID 一覧（非空・空なら {@code -1L}）
     * @param mutedTeamIds       ミュート中のチーム scopeId 一覧（非空・空なら {@code -1L}）
     * @param mutedOrgIds        ミュート中の組織 scopeId 一覧（非空・空なら {@code -1L}）
     * @param cursorId           カーソル（この id 未満を取得）。null なら先頭から
     * @param pageable           取得件数
     * @return マイフィード投稿一覧（id 降順）
     */
    @Query("""
            SELECT p FROM TimelinePostEntity p
            WHERE (
                   (p.scopeType = com.mannschaft.app.timeline.PostScopeType.TEAM
                        AND p.scopeId IN :teamIds
                        AND p.scopeId NOT IN :mutedTeamIds)
                OR (p.scopeType = com.mannschaft.app.timeline.PostScopeType.ORGANIZATION
                        AND p.scopeId IN :orgIds
                        AND p.scopeId NOT IN :mutedOrgIds)
                OR (p.scopeType = com.mannschaft.app.timeline.PostScopeType.ORGANIZATION
                        AND p.deliveryScope IN (com.mannschaft.app.timeline.PostDeliveryScope.CHILDREN,
                                                com.mannschaft.app.timeline.PostDeliveryScope.DESCENDANTS)
                        AND p.scopeId IN :ancestorOrgIdsNear
                        AND p.scopeId NOT IN :mutedOrgIds)
                OR (p.scopeType = com.mannschaft.app.timeline.PostScopeType.ORGANIZATION
                        AND p.deliveryScope = com.mannschaft.app.timeline.PostDeliveryScope.DESCENDANTS
                        AND p.scopeId IN :ancestorOrgIdsFar
                        AND p.scopeId NOT IN :mutedOrgIds)
              )
              AND p.parentId IS NULL
              AND p.status = com.mannschaft.app.timeline.PostStatus.PUBLISHED
              AND (:cursorId IS NULL OR p.id < :cursorId)
            ORDER BY p.id DESC
            """)
    List<TimelinePostEntity> findMyFeed(
            @Param("teamIds") List<Long> teamIds,
            @Param("orgIds") List<Long> orgIds,
            @Param("ancestorOrgIdsNear") List<Long> ancestorOrgIdsNear,
            @Param("ancestorOrgIdsFar") List<Long> ancestorOrgIdsFar,
            @Param("mutedTeamIds") List<Long> mutedTeamIds,
            @Param("mutedOrgIds") List<Long> mutedOrgIds,
            @Param("cursorId") Long cursorId,
            Pageable pageable);

    @Query("""
            SELECT p FROM TimelinePostEntity p
            WHERE p.scopeType = com.mannschaft.app.timeline.PostScopeType.VILLAGE
              AND p.scopeVillageId IN :villageIds
              AND p.parentId IS NULL
              AND p.status = com.mannschaft.app.timeline.PostStatus.PUBLISHED
              AND (:cursorId IS NULL OR p.id < :cursorId)
            ORDER BY p.id DESC
            """)
    List<TimelinePostEntity> findMyVillageFeed(
            @Param("villageIds") List<UUID> villageIds,
            @Param("cursorId") Long cursorId,
            Pageable pageable);

    /**
     * ユーザーの投稿一覧を取得する（scope 無視・全件）。
     *
     * <p><strong>公開 API（{@code GET /timeline/users/{userId}/posts}）からは呼ばないこと。</strong>
     * TEAM/ORGANIZATION/PERSONAL/VILLAGE を問わず対象ユーザーの全 PUBLISHED 投稿を返すため、
     * 呼び出し元が非メンバーでも scope 混在で漏洩する（BOLA）。GDPR 個人データ収集
     * （{@code PersonalDataCollector}）・ダッシュボード自分の投稿表示（{@code DashboardService}）等、
     * 「対象ユーザー本人の全件」を要する内部用途専用。公開 API は
     * {@link #findByUserIdVisibleToCaller} を使うこと（認可根治 Wave3-B7-timeline）。</p>
     */
    @Query("SELECT p FROM TimelinePostEntity p WHERE p.userId = :userId "
            + "AND p.parentId IS NULL AND p.status = 'PUBLISHED' ORDER BY p.createdAt DESC")
    List<TimelinePostEntity> findByUserIdOrderByCreatedAtDesc(
            @Param("userId") Long userId, Pageable pageable);

    /**
     * 本人の投稿（公開済み・返信以外）が属する指定スコープ種別のスコープ ID（重複なし。CMP-261124-0159・AC-0159-23）。
     * 個人ダッシュボードの「自分の投稿」で、閲覧できなくなったチームを一括判定するための投影。
     */
    @Query("SELECT DISTINCT p.scopeId FROM TimelinePostEntity p WHERE p.userId = :userId "
            + "AND p.parentId IS NULL AND p.status = 'PUBLISHED' AND p.scopeType = :scopeType")
    List<Long> findDistinctOwnPostScopeIds(
            @Param("userId") Long userId, @Param("scopeType") PostScopeType scopeType);

    /**
     * 本人の投稿一覧（{@link #findByUserIdOrderByCreatedAtDesc} と同条件）から、指定スコープ種別の指定スコープ ID への
     * 投稿を除いて新しい順に返す（CMP-261124-0159・AC-0159-23。除外は件数の制限より前に効く）。
     */
    @Query("SELECT p FROM TimelinePostEntity p WHERE p.userId = :userId "
            + "AND p.parentId IS NULL AND p.status = 'PUBLISHED' "
            + "AND NOT (p.scopeType = :scopeType AND p.scopeId IN :excludedScopeIds) ORDER BY p.createdAt DESC")
    List<TimelinePostEntity> findOwnPostsExcludingScopeIds(
            @Param("userId") Long userId, @Param("scopeType") PostScopeType scopeType,
            @Param("excludedScopeIds") java.util.Collection<Long> excludedScopeIds, Pageable pageable);

    /**
     * ユーザーの投稿一覧を取得する（呼び出し元から可視な scope のみ。認可根治 Wave3-B7-timeline）。
     *
     * <p>{@code GET /timeline/users/{userId}/posts} 専用。対象ユーザー本人が呼び出し元の場合は
     * 自分の全投稿（scope 不問）、他人が呼び出す場合は PUBLIC + 呼び出し元が所属する
     * TEAM/ORGANIZATION/VILLAGE scope の投稿のみに限定する（PERSONAL・非所属 scope は除外・BOLA 対策）。</p>
     *
     * <p>{@code teamIds}/{@code orgIds}/{@code villageIds} は呼び出し側で空にならないことを
     * 保証すること（{@code findMyFeed} と同じ規約・ダミー値で {@code IN ()} エラーを回避）。</p>
     *
     * @param targetUserId 投稿一覧の対象ユーザー ID
     * @param callerUserId 呼び出し元ユーザー ID（自分一致なら scope 不問で全件可視）
     * @param teamIds      呼び出し元が所属する TEAM scopeId 一覧（非空）
     * @param orgIds       呼び出し元が所属する ORGANIZATION scopeId 一覧（非空）
     * @param villageIds   呼び出し元が所属する村 ID 一覧（非空）
     * @param pageable     取得件数
     */
    @Query("""
            SELECT p FROM TimelinePostEntity p
            WHERE p.userId = :targetUserId
              AND p.parentId IS NULL
              AND p.status = com.mannschaft.app.timeline.PostStatus.PUBLISHED
              AND (:excludeVillage = false OR p.scopeType <> com.mannschaft.app.timeline.PostScopeType.VILLAGE)
              AND (
                p.userId = :callerUserId
                OR p.scopeType = com.mannschaft.app.timeline.PostScopeType.PUBLIC
                OR (p.scopeType = com.mannschaft.app.timeline.PostScopeType.TEAM AND p.scopeId IN :teamIds)
                OR (p.scopeType = com.mannschaft.app.timeline.PostScopeType.ORGANIZATION AND p.scopeId IN :orgIds)
                OR (p.scopeType = com.mannschaft.app.timeline.PostScopeType.ORGANIZATION
                        AND p.deliveryScope IN (com.mannschaft.app.timeline.PostDeliveryScope.CHILDREN,
                                                com.mannschaft.app.timeline.PostDeliveryScope.DESCENDANTS)
                        AND p.scopeId IN :ancestorOrgIdsNear)
                OR (p.scopeType = com.mannschaft.app.timeline.PostScopeType.ORGANIZATION
                        AND p.deliveryScope = com.mannschaft.app.timeline.PostDeliveryScope.DESCENDANTS
                        AND p.scopeId IN :ancestorOrgIdsFar)
                OR (p.scopeType = com.mannschaft.app.timeline.PostScopeType.VILLAGE AND p.scopeVillageId IN :villageIds)
              )
            ORDER BY p.createdAt DESC
            """)
    List<TimelinePostEntity> findByUserIdVisibleToCaller(
            @Param("targetUserId") Long targetUserId,
            @Param("callerUserId") Long callerUserId,
            @Param("teamIds") List<Long> teamIds,
            @Param("orgIds") List<Long> orgIds,
            @Param("ancestorOrgIdsNear") List<Long> ancestorOrgIdsNear,
            @Param("ancestorOrgIdsFar") List<Long> ancestorOrgIdsFar,
            @Param("villageIds") List<UUID> villageIds,
            @Param("excludeVillage") boolean excludeVillage,
            Pageable pageable);

    /**
     * 投稿のリプライ一覧を会話の古い順（{@code createdAt} 昇順）で先頭から取得する。
     *
     * <p>投稿詳細の {@code recentReplies}（会話の古い順・先頭 N 件のプレビュー）取得に使う。
     * 「最新 N 件」ではなく「先頭 N 件」である点に注意（リプライ一覧の ID 昇順ページングと一貫させるため）。</p>
     */
    @Query("SELECT p FROM TimelinePostEntity p WHERE p.parentId = :parentId "
            + "AND p.status = 'PUBLISHED' ORDER BY p.createdAt ASC")
    List<TimelinePostEntity> findRepliesByParentId(
            @Param("parentId") Long parentId, Pageable pageable);

    /**
     * 投稿のリプライ一覧をカーソル（投稿 ID 昇順）で取得する。
     *
     * <p>リプライ一覧 API（{@code GET /timeline/posts/{id}/replies}）のページネーション用。
     * リプライは時系列（= ID 昇順・auto-increment のため単調増加）で並べ、{@code cursor} が指定された
     * 場合は「その ID より後（新しい）」のリプライを取得する。{@code cursor} が null なら先頭から。</p>
     *
     * @param parentId 親投稿 ID
     * @param cursor   起点カーソル（この ID より大きい ID を取得）。null なら先頭から
     * @param pageable ページング（件数）
     * @return リプライ一覧（ID 昇順）
     */
    @Query("SELECT p FROM TimelinePostEntity p WHERE p.parentId = :parentId "
            + "AND p.status = 'PUBLISHED' "
            + "AND (:cursor IS NULL OR p.id > :cursor) "
            + "ORDER BY p.id ASC")
    List<TimelinePostEntity> findRepliesByParentIdAfterCursor(
            @Param("parentId") Long parentId, @Param("cursor") Long cursor, Pageable pageable);

    /**
     * ピン留め投稿一覧を取得する。
     */
    @Query("SELECT p FROM TimelinePostEntity p WHERE p.scopeType = :scopeType AND p.scopeId = :scopeId "
            + "AND p.isPinned = true AND p.status = 'PUBLISHED' ORDER BY p.createdAt DESC")
    List<TimelinePostEntity> findPinnedPosts(
            @Param("scopeType") PostScopeType scopeType, @Param("scopeId") Long scopeId);

    /**
     * 村スコープのピン留め投稿一覧を取得する（認可根治 Wave6）。
     *
     * <p>VILLAGE 投稿は村の識別子を {@code scope_village_id}（UUIDv7）側に持ち、
     * {@code scope_id} は NOT NULL 制約のため常に 0 が入る。したがって
     * {@link #findPinnedPosts} を {@code (VILLAGE, 0)} で引くと <b>全村のピン留め投稿が
     * 種別一致だけで混在する</b>。本クエリは村 ID を複合キーとして絞ることで
     * 村をまたいだ混在を構造的に防ぐ（ガード側の
     * {@code TimelinePostService#requireVillageMember} と合わせた多層防御）。</p>
     *
     * @param villageId 村 ID（UUIDv7）
     * @return 当該村のピン留め投稿一覧（新着順）
     */
    @Query("""
            SELECT p FROM TimelinePostEntity p
            WHERE p.scopeVillageId = :villageId
              AND p.isPinned = true
              AND p.status = com.mannschaft.app.timeline.PostStatus.PUBLISHED
            ORDER BY p.createdAt DESC
            """)
    List<TimelinePostEntity> findPinnedByVillageId(@Param("villageId") UUID villageId);

    /**
     * 全文検索で投稿を取得する（可視 scope 絞り込み込み。認可根治 Wave3-B7-timeline）。
     *
     * <p>{@code teamIds}/{@code orgIds} は呼び出し側で空にならないことを保証すること
     * （空の場合は native SQL の {@code IN ()} が構文エラーになるため、ダミー値
     * {@code List.of(-1L)} 等で埋めること。{@code findMyFeed} と同じ規約）。</p>
     *
     * @param keyword 検索キーワード
     * @param teamIds 呼び出し元が所属する TEAM scopeId 一覧（非空）
     * @param orgIds  呼び出し元が所属する ORGANIZATION scopeId 一覧（非空）
     * @param userId  呼び出し元ユーザー ID（PERSONAL 投稿の自分一致判定用）
     * @param limit   取得件数上限
     */
    @Query(value = SEARCH_QUERY, nativeQuery = true)
    List<TimelinePostEntity> searchByKeyword(
            @Param("keyword") String keyword,
            @Param("teamIds") List<Long> teamIds,
            @Param("orgIds") List<Long> orgIds,
            @Param("ancestorOrgIdsNear") List<Long> ancestorOrgIdsNear,
            @Param("ancestorOrgIdsFar") List<Long> ancestorOrgIdsFar,
            @Param("userId") Long userId,
            @Param("limit") int limit);

    // ====================================================================
    // F19.1 Phase 7 — 公開タイムライン投稿（未ログインアクセス用）
    // TODO: クロスドメイン参照(publicview→timeline)。将来はイベント駆動で分離予定
    // ====================================================================

    /**
     * チームスコープの公開タイムライン投稿一覧を取得する（F19.1 Phase 7）。
     *
     * <p>対象: scopeType=TEAM、scopeId=teamId、status=PUBLISHED、public_visible=true、
     * 根投稿のみ（parentId IS NULL）。</p>
     *
     * @param teamId   チーム ID
     * @param pageable ページネーション
     * @return 公開タイムライン投稿のページ
     */
    @Query("""
            SELECT p FROM TimelinePostEntity p
            WHERE p.scopeType = com.mannschaft.app.timeline.PostScopeType.TEAM
              AND p.scopeId = :teamId
              AND p.parentId IS NULL
              AND p.status = com.mannschaft.app.timeline.PostStatus.PUBLISHED
              AND p.publicVisible = true
            ORDER BY p.createdAt DESC
            """)
    Page<TimelinePostEntity> findPublicByTeamId(@Param("teamId") Long teamId, Pageable pageable);

    /**
     * 組織スコープの公開タイムライン投稿一覧を取得する（F19.1 Phase 7）。
     *
     * <p>対象: scopeType=ORGANIZATION、scopeId=orgId、status=PUBLISHED、public_visible=true、
     * 根投稿のみ（parentId IS NULL）。</p>
     *
     * @param orgId    組織 ID
     * @param pageable ページネーション
     * @return 公開タイムライン投稿のページ
     */
    @Query("""
            SELECT p FROM TimelinePostEntity p
            WHERE p.scopeType = com.mannschaft.app.timeline.PostScopeType.ORGANIZATION
              AND p.scopeId = :orgId
              AND p.parentId IS NULL
              AND p.status = com.mannschaft.app.timeline.PostStatus.PUBLISHED
              AND p.publicVisible = true
            ORDER BY p.createdAt DESC
            """)
    Page<TimelinePostEntity> findPublicByOrganizationId(@Param("orgId") Long orgId, Pageable pageable);

    // ====================================================================
    // F17.1 Phase 1 — 村スコープ検索 / フィード（B10 担当範囲：読み取り専用）
    // ====================================================================

    /**
     * 村スコープのタイムライン投稿を部分一致で検索する（F17.1 §4.12）。
     *
     * <p>{@code scope_village_id} 一致 + parentId IS NULL（根投稿のみ）+ PUBLISHED ステータス。
     * 削除済みは {@code @SQLRestriction} により自動除外される。</p>
     */
    @Query("""
            SELECT p FROM TimelinePostEntity p
            WHERE p.scopeVillageId = :villageId
              AND p.parentId IS NULL
              AND p.status = com.mannschaft.app.timeline.PostStatus.PUBLISHED
              AND LOWER(p.content) LIKE LOWER(CONCAT('%', :q, '%'))
            ORDER BY p.createdAt DESC
            """)
    List<TimelinePostEntity> searchByVillageIdAndKeyword(
            @Param("villageId") UUID villageId,
            @Param("q") String q,
            Pageable pageable);

    /** 村スコープのタイムライン投稿検索結果件数（ページャ用）。 */
    @Query("""
            SELECT COUNT(p) FROM TimelinePostEntity p
            WHERE p.scopeVillageId = :villageId
              AND p.parentId IS NULL
              AND p.status = com.mannschaft.app.timeline.PostStatus.PUBLISHED
              AND LOWER(p.content) LIKE LOWER(CONCAT('%', :q, '%'))
            """)
    long countByVillageIdAndKeyword(
            @Param("villageId") UUID villageId,
            @Param("q") String q);

    /**
     * 村スコープの最新タイムライン投稿 N 件を返す（F17.1 §4.13 ダッシュボード集約用）。
     */
    @Query("""
            SELECT p FROM TimelinePostEntity p
            WHERE p.scopeVillageId = :villageId
              AND p.parentId IS NULL
              AND p.status = com.mannschaft.app.timeline.PostStatus.PUBLISHED
            ORDER BY p.createdAt DESC
            """)
    List<TimelinePostEntity> findLatestByVillageId(
            @Param("villageId") UUID villageId, Pageable pageable);

    /**
     * {@link #findLatestByVillageId} の村 ID 群版（ダッシュボード村フィードの N+1 解消用）。
     *
     * <p>村ごとに最新 {@code perVillage} 件を window 関数で切り出す（村数によらず SQL は 1 本）。
     * 条件・並び順（created_at 降順）は単一版と同一。native のため {@code @SQLRestriction} は効かず、
     * {@code deleted_at IS NULL} を明示する。</p>
     */
    @Query(value = """
            SELECT x.* FROM (
              SELECT p.*, ROW_NUMBER() OVER (
                       PARTITION BY p.scope_village_id ORDER BY p.created_at DESC, p.id DESC) AS rn
              FROM timeline_posts p
              WHERE p.scope_village_id IN (:villageIds)
                AND p.parent_id IS NULL
                AND p.status = 'PUBLISHED'
                AND p.deleted_at IS NULL
            ) x
            WHERE x.rn <= :perVillage
            ORDER BY x.created_at DESC, x.id DESC
            """, nativeQuery = true)
    List<TimelinePostEntity> findLatestByVillageIds(
            @Param("villageIds") java.util.Collection<UUID> villageIds,
            @Param("perVillage") int perVillage);

    /**
     * 村スコープ（scope_village_id）でタイムラインフィードを取得する。
     *
     * <p>getFeed エンドポイントから scopeType=VILLAGE で呼ばれる。
     * scope_village_id に村 UUID を保持する投稿を新着順で返す。</p>
     *
     * @param villageId 村 ID（UUIDv7）
     * @param pageable  ページネーション
     * @return 村スコープのフィード投稿一覧
     */
    @Query("""
            SELECT p FROM TimelinePostEntity p
            WHERE p.scopeVillageId = :villageId
              AND p.parentId IS NULL
              AND p.status = com.mannschaft.app.timeline.PostStatus.PUBLISHED
            ORDER BY p.createdAt DESC
            """)
    List<TimelinePostEntity> findFeedByVillageId(
            @Param("villageId") UUID villageId,
            Pageable pageable);

    /** 村フィードの通常投稿を ID 降順のカーソルで取得する。 */
    @Query("""
            SELECT p FROM TimelinePostEntity p
            WHERE p.scopeType = com.mannschaft.app.timeline.PostScopeType.VILLAGE
              AND p.scopeVillageId = :villageId
              AND p.parentId IS NULL
              AND p.status = com.mannschaft.app.timeline.PostStatus.PUBLISHED
              AND p.isPinned = false
              AND (:cursor IS NULL OR p.id < :cursor)
            ORDER BY p.id DESC
            """)
    List<TimelinePostEntity> findFeedPageByVillageId(
            @Param("villageId") UUID villageId,
            @Param("cursor") Long cursor,
            Pageable pageable);

    // ====================================================================
    // F17.1 Phase 3-β — 村史月次集計（村ドメインから read-only 呼出）
    // TODO: 将来は VillagePostCreatedEvent によるカウンタ非同期更新へ分離予定。
    // ====================================================================

    /**
     * 村スコープのタイムライン投稿件数を期間で集計する。
     */
    @Query("""
            SELECT COUNT(p) FROM TimelinePostEntity p
            WHERE p.scopeVillageId = :villageId
              AND p.parentId IS NULL
              AND p.status = com.mannschaft.app.timeline.PostStatus.PUBLISHED
              AND p.createdAt >= :fromInclusive
              AND p.createdAt <  :toExclusive
            """)
    long countByVillageIdAndCreatedAtBetween(
            @Param("villageId") UUID villageId,
            @Param("fromInclusive") java.time.LocalDateTime fromInclusive,
            @Param("toExclusive") java.time.LocalDateTime toExclusive);

    /**
     * 退会30日後の強匿名化: 本人の投稿の本名スナップショットを固定文字列へ上書きする（論理削除行も対象）。
     * ネイティブクエリで @SQLRestriction を回避し、updated_at は変えない。作者 ID は孤児 ID のまま残す。
     *
     * @return 更新した行数
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "UPDATE timeline_posts SET author_real_name_snapshot = :label, updated_at = updated_at "
            + "WHERE user_id = :userId AND author_real_name_snapshot IS NOT NULL", nativeQuery = true)
    int anonymizeAuthorRealNameSnapshot(@Param("userId") Long userId, @Param("label") String label);

    /**
     * 管理操作（CMP-261216-0924）: 未削除の投稿の本文を書き換え、編集回数を 1 増やす。
     *
     * <p>到達判定がトランザクションの外で取得した投稿をトランザクションの中で取り直さない（同じ投稿の重複取得をしない）ため、
     * 変える列だけを条件付きで書く。他の列（リアクション数・返信数など）は読み直さないので上書きしない。
     * 自動フラッシュ・永続化文脈の消去は呼び出し側の文脈を変えないよう行わない。時刻は JPA 経路と同じ UTC 壁時計で格納するため
     * SQL の {@code UTC_TIMESTAMP()} で書く（Java の壁時計を束縛しない。番人 {@code RawSqlTimeColumnGuardTest}）。</p>
     *
     * <p>取得してから書くまでの間の他者の書き込みを上書きしないよう、次の 2 つも条件にする（検分 Codex 3回目）。</p>
     * <ul>
     *   <li>編集回数が取得時の値のまま（{@code expectedEditCount}）。並行して編集されていれば 0 行になり、
     *       後の編集が先の編集を履歴ごと消さない（楽観的な排他）。</li>
     *   <li>編集を禁じる状態（{@code HIDDEN}）でない。到達判定の後に非表示にされた投稿は書かない。</li>
     * </ul>
     *
     * @return 更新した行数（並行して削除・編集・非表示にされていれば 0。理由は {@link #findLiveStatus} で見分ける）
     */
    @Modifying
    @Query(value = "UPDATE timeline_posts SET content = :content, edit_count = edit_count + 1, updated_at = UTC_TIMESTAMP() "
            + "WHERE id = :id AND deleted_at IS NULL AND edit_count = :expectedEditCount AND status <> 'HIDDEN'",
            nativeQuery = true)
    int updateContentIfUnchanged(@Param("id") Long id, @Param("content") String content,
                                 @Param("expectedEditCount") int expectedEditCount);

    /**
     * 管理操作（CMP-261216-0924）: 条件付き UPDATE が 0 行だったときに理由を見分けるための、未削除の投稿の状態。
     * 投稿の Entity を読み込まない（1 列だけ。失敗時にだけ呼ぶ）。
     *
     * <p><b>ロック読み取り（{@code FOR UPDATE}）で最新のコミット済みの行を読む</b>（Codex 4回目の検分）。InnoDB の
     * REPEATABLE READ では、取引の最初の整合読み取りでスナップショットが決まる。その後に別の取引が HIDDEN 化・論理削除を
     * コミットすると、条件付き UPDATE（最新の行を読む）は 0 行になるのに、普通の SELECT は古いスナップショットの
     * PUBLISHED を返し、403・404 のはずが 409 になる。ロック読み取りは UPDATE と同じく最新の行を読むので、
     * 0 行の理由と食い違わない。ロックは失敗を返す取引の終わりまでの短いもので、失敗時にしか取らない。</p>
     *
     * @return 未削除なら状態（{@code PostStatus} の名前）、論理削除済み・不在なら空
     */
    @Query(value = "SELECT status FROM timeline_posts WHERE id = :id AND deleted_at IS NULL FOR UPDATE", nativeQuery = true)
    Optional<String> findLiveStatus(@Param("id") Long id);

    /**
     * 管理操作（CMP-261216-0924）: 条件付き UPDATE で書いた更新日時を読み返す（応答を DB と一致させる。
     * 時刻は SQL の {@code UTC_TIMESTAMP()} で書くので Java 側では分からない）。投稿の Entity は読み込まない。
     *
     * @return 更新日時（不在なら空）
     */
    @Query(value = "SELECT updated_at FROM timeline_posts WHERE id = :id", nativeQuery = true)
    Optional<LocalDateTime> findUpdatedAt(@Param("id") Long id);

    /**
     * 管理操作（CMP-261216-0924）: 未削除の投稿のピン留め状態を書く（{@link #updateContentIfUnchanged} と同じ理由で条件付き）。
     *
     * @return 更新した行数（並行して削除されていれば 0）
     */
    @Modifying
    @Query(value = "UPDATE timeline_posts SET is_pinned = :pinned, updated_at = UTC_TIMESTAMP() "
            + "WHERE id = :id AND deleted_at IS NULL", nativeQuery = true)
    int updatePinnedIfNotDeleted(@Param("id") Long id, @Param("pinned") boolean pinned);

    /**
     * 管理操作（CMP-261216-0924）: 未削除の投稿を論理削除する（{@link #updateContentIfUnchanged} と同じ理由で条件付き）。
     * 並行した二重削除では片方だけが 1 行を得るので、返信数の二重減算を防ぐ判定にも使う。
     *
     * @return 更新した行数（並行して削除されていれば 0）
     */
    @Modifying
    @Query(value = "UPDATE timeline_posts SET deleted_at = UTC_TIMESTAMP(), status = 'DELETED', updated_at = UTC_TIMESTAMP() "
            + "WHERE id = :id AND deleted_at IS NULL", nativeQuery = true)
    int softDeleteIfNotDeleted(@Param("id") Long id);
}
