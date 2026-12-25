package com.mannschaft.app.organization.repository;

import com.mannschaft.app.common.ScopeClosureState;

import com.mannschaft.app.membership.query.ScopeMemberCountSql;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.organization.visibility.OrganizationVisibilityProjection;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 組織リポジトリ。
 */
public interface OrganizationRepository extends JpaRepository<OrganizationEntity, Long> {

    @Query(value = ScopeMemberCountSql.ORGANIZATION, nativeQuery = true)
    List<Object[]> countLiveMembersByScopeIds(@Param("scopeIds") Collection<Long> scopeIds);

    @Query(value = ScopeMemberCountSql.TEAM, nativeQuery = true)
    List<Object[]> countLiveAffiliatedTeamMembersByScopeIds(@Param("scopeIds") Collection<Long> scopeIds);

    /**
     * 指定 ID のうち ACTIVE（承諾済み）かつ未アーカイブ・未削除の組織 ID だけを返す
     * （グローバル検索の閲覧者スコープ解決。CMP-261116-0722）。
     */
    @Query("""
            SELECT o.id FROM OrganizationEntity o WHERE o.id IN :ids
              AND o.lifecycleStatus = com.mannschaft.app.organization.entity.OrganizationEntity.LifecycleStatus.ACTIVE
              AND o.archivedAt IS NULL AND o.deletedAt IS NULL
            """)
    List<Long> findActiveIdsByIdIn(@Param("ids") Collection<Long> ids);

    /**
     * 指定 ID のうち、未ログイン公開ページと同じ条件（visibility = PUBLIC・ACTIVE・未アーカイブ・未削除。
     * {@link #findPublicOrganizationById(Long)} と同一）を満たす組織 ID だけを返す
     * （グローバル検索 ARTICLE の公開経路。CMP-261116-0722 PR-5）。
     */
    @Query("""
            SELECT o.id FROM OrganizationEntity o WHERE o.id IN :ids
              AND o.visibility = com.mannschaft.app.organization.entity.OrganizationEntity.Visibility.PUBLIC
              AND o.lifecycleStatus = com.mannschaft.app.organization.entity.OrganizationEntity.LifecycleStatus.ACTIVE
              AND o.archivedAt IS NULL AND o.deletedAt IS NULL
            """)
    List<Long> findPublicIdsByIdIn(@Param("ids") Collection<Long> ids);

    /**
     * カスタムスラッグで組織を取得する（URL識別子）。
     *
     * @param slug URL に使用するカスタムスラッグ
     * @return 対応する組織エンティティ
     */
    Optional<OrganizationEntity> findBySlugAndDeletedAtIsNull(String slug);

    /**
     * カスタムスラッグで組織を取得する（URL識別子。ACTIVE 限定）。
     *
     * <p>柱②-3 検分 P1-2 根治: {@code findBySlugAndDeletedAtIsNull} は PROVISIONED
     * （承諾前の事前作成状態）も返してしまい、{@code resolveOrgId} 経由で公開判定前に
     * PROVISIONED スコープへ到達できてしまう恐れがあった。全ての slug 解決の入口は
     * このメソッドへ差し替え、{@code lifecycleStatus = ACTIVE} を必須条件とする。
     * SYSTEM_ADMIN の管理系・プロビジョニング自身は ID 直参照（{@code findById}）で
     * PROVISIONED 行に到達するため、本メソッドの対象外で影響しない。</p>
     *
     * @param slug URL に使用するカスタムスラッグ
     * @return ACTIVE かつ未削除の組織エンティティ
     */
    Optional<OrganizationEntity> findBySlugAndDeletedAtIsNullAndLifecycleStatus(
            String slug, OrganizationEntity.LifecycleStatus lifecycleStatus);

    /**
     * 指定スラッグが既に使用中かどうか確認する（一意性チェック用）。
     *
     * @param slug チェック対象のスラッグ
     * @return 使用中の場合 true
     */
    boolean existsBySlugAndDeletedAtIsNull(String slug);

    /**
     * 論理削除済み・PROVISIONEDを含めて slug の使用件数を数える（slug 永久予約の判定用）。
     *
     * <p>{@code @SQLRestriction} を回避するネイティブクエリ。DB の一意索引は論理削除行も含めて一意のため、
     * 存在確認も論理削除済みを含めないと INSERT が一意制約違反（500）になる。
     * 論理削除済みの slug は永久予約（再利用不可）。</p>
     *
     * @param slug チェック対象のスラッグ
     * @return 使用件数（0 または 1）
     */
    @Query(value = "SELECT COUNT(*) FROM organizations WHERE slug = :slug", nativeQuery = true)
    long countBySlugIncludingDeleted(@Param("slug") String slug);

    /**
     * slug が論理削除済みを含めて使用中か。永久予約の判定に使う。
     *
     * @param slug チェック対象のスラッグ
     * @return 使用中なら true
     */
    default boolean existsBySlugIncludingDeleted(String slug) {
        return countBySlugIncludingDeleted(slug) > 0;
    }

    List<OrganizationEntity> findByVisibility(OrganizationEntity.Visibility visibility);

    // 組織行の PESSIMISTIC_WRITE 取得は、後段（4-A と共用）の findByIdForUpdate を使う（F01.2.1 §6.1 step 7・§6.9）。

    // existsByName は柱③-A で撤去済み（ORG_002 一律ブロックの残骸。検分P2-6是正）。
    // 同名許可のため、代わりに findActiveByNormalizedName(ForUpdate) を使う。

    /**
     * CMP-260901-1538 柱③-A: 同名確認フロー用の候補検索。
     *
     * <p>検分第5巡是正: クエリ側の {@code TRIM()} を撤去した。Java の
     * {@link String#trim()} は制御文字（タブ・改行等）も除去するのに対し MySQL の
     * {@code TRIM()} は半角スペースのみ除去するため、両者を混在させると正規化基準が
     * 食い違う（{@code "foo\t"} が Java 側では {@code "foo"} と同一視されるが DB 側では
     * 別名として扱われる）。そのため呼び出し元は
     * {@code DuplicateNameNormalizer#trimSpaces}（MySQL {@code TRIM()} と同じ規則）で
     * 正規化済みの値を渡す契約とし、本クエリは {@code name_trimmed} 列との単純な等価比較のみ
     * 行う（生成列 {@code name_trimmed} は {@code GENERATED ALWAYS AS (TRIM(name)) STORED}・
     * 索引付き。V201 マイグレーション参照）。照合順序は列自体が {@code utf8mb4_0900_ai_ci}
     * （大文字小文字・アクセントを区別しない）のため明示指定は不要。ACTIVE
     * （{@code lifecycleStatus=ACTIVE}）かつ未削除（{@code @SQLRestriction} により自動除外）
     * のみを対象とする。作成 TX 内で呼ばれることを想定し、常に最新状態を反映する。</p>
     *
     * @param nameTrimmed {@code DuplicateNameNormalizer#trimSpaces} で正規化済みの名称
     * @return 同名の ACTIVE 組織一覧
     */
    @Query(value = "SELECT * FROM organizations "
            + "WHERE deleted_at IS NULL AND lifecycle_status = 'ACTIVE' "
            + "AND name_trimmed = :nameTrimmed",
            nativeQuery = true)
    List<OrganizationEntity> findActiveByNormalizedName(@Param("nameTrimmed") String nameTrimmed);

    /**
     * CMP-260901-1538 柱③-A 検分P1-2/第4〜5巡是正: {@link #findActiveByNormalizedName} の
     * ロッキングリード版。
     *
     * <p>{@code FOR UPDATE} により InnoDB の REPEATABLE READ スナップショットを無視して
     * <b>最新のコミット済みデータ</b>を読む（呼び出し元がこのクエリより前に他のクエリを
     * 発行しトランザクションのスナップショットが既に確立していても安全）。
     * {@code name_trimmed} の索引を使うことで、{@code FOR UPDATE} が索引レンジロックに
     * 収まり、全表ロック（＝無関係な名称の作成まで巻き込んでブロックする事故）を避ける。
     * {@code DuplicateNameGuardService#checkForCreateAndRun} が行ロック保持中に呼ぶことを
     * 前提とし、同名候補の TOCTOU（確認時点と作成時点の乖離）を防ぐ。
     * クエリ側の {@code TRIM()} を撤去した理由は {@link #findActiveByNormalizedName} と同じ
     * （検分第5巡是正）。</p>
     *
     * @param nameTrimmed {@code DuplicateNameNormalizer#trimSpaces} で正規化済みの名称
     * @return 同名の ACTIVE 組織一覧（最新コミット済み状態）
     */
    @Query(value = "SELECT * FROM organizations "
            + "WHERE deleted_at IS NULL AND lifecycle_status = 'ACTIVE' "
            + "AND name_trimmed = :nameTrimmed FOR UPDATE",
            nativeQuery = true)
    List<OrganizationEntity> findActiveByNormalizedNameForUpdate(@Param("nameTrimmed") String nameTrimmed);

    /**
     * 組織行を排他ロックして取得する（F01.2.1 チームグループの作成・並び替え・削除の直列化用）。
     *
     * <p>グループの上限判定・末尾採番・並び替えは「読んでから書く」ため、同じ組織への並行操作を
     * 組織行のロックで直列化する。</p>
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM OrganizationEntity o WHERE o.id = :id")
    Optional<OrganizationEntity> findByIdForUpdate(@Param("id") Long id);

    /**
     * 組織行を共有ロック（{@code SELECT ... FOR SHARE}）で取得する（F01.2.1 2-D・§6.9）。
     *
     * <p>招待のコミット後の組織の読み直しに使う。組織のアーカイブ（{@link #findByIdForUpdate}）がロックを持っている間は待ち、
     * コミット後の状態を読む。共有ロック同士は互いを待たない。</p>
     */
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("SELECT o FROM OrganizationEntity o WHERE o.id = :id")
    Optional<OrganizationEntity> findByIdForShare(@Param("id") Long id);

    /**
     * 組織をキーワード検索する（公開検索）。
     *
     * <p>認可根治 Wave6: 結果は <b>PUBLIC かつ未アーカイブ</b>の組織のみに限定する。
     * 未認証でも到達しうる公開検索であり、閲覧者ごとの可視性解決を行わないため、
     * {@code TeamRepository#searchPublicTeams} と同じ「公開スコープのみ返す」流儀に揃える。
     * 論理削除済みは Entity の {@code @SQLRestriction("deleted_at IS NULL")} が除外する。</p>
     *
     * @param keyword  組織名 / カナに対する部分一致キーワード（空文字は全件相当）
     * @param pageable ページング情報
     * @return PUBLIC かつ未アーカイブな組織のページ
     */
    @Query("""
            SELECT o FROM OrganizationEntity o
            WHERE o.visibility = com.mannschaft.app.organization.entity.OrganizationEntity.Visibility.PUBLIC
              AND o.lifecycleStatus = com.mannschaft.app.organization.entity.OrganizationEntity.LifecycleStatus.ACTIVE
              AND o.archivedAt IS NULL
              AND (o.name LIKE %:keyword% OR o.nameKana LIKE %:keyword%)
            """)
    Page<OrganizationEntity> searchByKeyword(@Param("keyword") String keyword, Pageable pageable);

    /**
     * TODO スコープ slug 解決用: 指定 ID 集合の id → slug マッピングを一括取得する。
     *
     * <p>TodoResponseConverter が「My TODO」一覧で scopeSlug を充填する際に N+1 を避けるため
     * バッチ取得する。slug のみを SELECT することで SELECT * より軽量。</p>
     *
     * @param ids 取得対象の組織 ID 集合（非空）
     * @return id → slug の Map（存在しない / 論理削除済みは除外）
     */
    @Query("SELECT o.id AS id, o.slug AS slug FROM OrganizationEntity o WHERE o.id IN :ids")
    List<Object[]> findIdAndSlugByIdIn(@Param("ids") Collection<Long> ids);

    /**
     * TODO スコープ slug 解決用: ID → slug の Map を返すデフォルトメソッド。
     *
     * @param ids 取得対象の組織 ID 集合
     * @return id → slug の Map（論理削除済みは @SQLRestriction で自動除外）
     */
    default Map<Long, String> findSlugMapByIdIn(Collection<Long> ids) {
        return findIdAndSlugByIdIn(ids).stream()
                .collect(Collectors.toMap(
                        row -> (Long) row[0],
                        row -> (String) row[1]
                ));
    }

    /**
     * マイページ 組織プロジェクト集約用: 指定 ID 集合の id → name（組織名）を一括取得する。
     *
     * <p>{@link #findIdAndSlugByIdIn(Collection)} の name 版。{@code @SQLRestriction("deleted_at IS NULL")}
     * により論理削除済みは自動除外される。</p>
     *
     * @param ids 取得対象の組織 ID 集合（非空）
     * @return id → name の Object[] リスト（[0]=id Long, [1]=name String）
     */
    @Query("SELECT o.id AS id, o.name AS name FROM OrganizationEntity o WHERE o.id IN :ids")
    List<Object[]> findIdAndNameByIdIn(@Param("ids") Collection<Long> ids);

    /**
     * マイページ 組織プロジェクト集約用: ID → name（組織名）の Map を返すデフォルトメソッド。
     *
     * @param ids 取得対象の組織 ID 集合
     * @return id → name の Map（論理削除済みは @SQLRestriction で自動除外）。ids が空なら空 Map
     */
    default Map<Long, String> findNameMapByIdIn(Collection<Long> ids) {
        return findIdAndNameByIdIn(ids).stream()
                .collect(Collectors.toMap(
                        row -> (Long) row[0],
                        row -> (String) row[1]
                ));
    }

    /**
     * 論理削除済みを含めてIDで検索する（restore用）。
     */
    @Query(value = "SELECT * FROM organizations WHERE id = :id", nativeQuery = true)
    Optional<OrganizationEntity> findByIdIncludingDeleted(@Param("id") Long id);

    @Query(value = "SELECT id FROM organizations WHERE slug = :slug AND lifecycle_status = 'ACTIVE'",
            nativeQuery = true)
    Optional<Long> findActiveIdBySlugIncludingDeleted(@Param("slug") String slug);

    /**
     * 論理削除済みを含めて ID 集合で検索する（F01.2.1 2-D・加盟の片付けの回復バッチの候補選び）。
     * 閉鎖の状態（{@code archived_at}・{@code deleted_at}・{@code closure_generation}）を JPA と同じ変換で読むため、Entity で返す。
     */
    @Query(value = "SELECT * FROM organizations WHERE id IN (:ids)", nativeQuery = true)
    List<OrganizationEntity> findAllByIdInIncludingDeleted(@Param("ids") java.util.Collection<Long> ids);

    /** 募集から渡された候補IDのうち、論理削除済みのスコープの閉鎖世代を取得する。 */
    @Query(value = """
            SELECT id, closure_generation AS closureGeneration
            FROM organizations
            WHERE id IN (:ids) AND deleted_at IS NOT NULL
            """, nativeQuery = true)
    List<ScopeClosureState.DeletedGenerationRow> findDeletedWaiverScopeGenerations(
            @Param("ids") java.util.Collection<Long> ids);

    /**
     * 論理削除済み組織を、確認した閉鎖世代に限って復元する。
     * @return 更新件数（0 = 対象なし・復元済み・閉鎖世代の変更）
     */
    @Modifying
    @Query(value = """
            UPDATE organizations
            SET deleted_at = NULL
            WHERE id = :id AND deleted_at IS NOT NULL AND closure_generation = :generation
            """, nativeQuery = true)
    int restoreById(@Param("id") Long id, @Param("generation") long generation);

    /**
     * 論理削除済みを含めた存在確認（restore前の 404 判定用）。
     */
    @Query(value = "SELECT COUNT(*) FROM organizations WHERE id = :id", nativeQuery = true)
    long countByIdIncludingDeleted(@Param("id") Long id);

    // ========================================
    // F01.2 階層表示API用
    // ========================================

    /**
     * 親組織IDのみを軽量に取得する（祖先チェーン構築用）。
     *
     * <p>{@code SQLRestriction("deleted_at IS NULL")} により論理削除済み組織はヒットしない。</p>
     *
     * @param id 対象組織ID
     * @return 親組織ID。トップレベル組織や対象不在の場合は空。
     */
    @Query("SELECT o.parentOrganizationId FROM OrganizationEntity o WHERE o.id = :id")
    Optional<Long> findParentOrganizationIdById(@Param("id") Long id);

    /**
     * 組織ID集合に対応する親組織IDを一括取得する。
     *
     * <p>組織階層の祖先展開では、同じ深度にある組織を1クエリで解決するために使う。
     * 呼び出し側は空集合を渡さない。</p>
     *
     * @param organizationIds 親組織IDを取得する組織ID集合
     * @return 実在する組織のIDと親組織IDの射影
     */
    @Query("SELECT o.id AS organizationId, o.parentOrganizationId AS parentOrganizationId "
            + "FROM OrganizationEntity o WHERE o.id IN :organizationIds")
    List<OrganizationParentIdProjection> findParentOrganizationIdProjectionsByIdIn(
            @Param("organizationIds") Collection<Long> organizationIds);

    /**
     * F01.2 子組織一覧カーソルページング用: 直近の子組織を「カーソル・可視性・ID 昇順」を
     * すべて SQL 側で解決した上でページ取得する。
     *
     * <p>旧 {@code findByParentOrganizationIdAndDeletedAtIsNull(parentId, pageable)} は
     * カーソル条件を持たず {@code PageRequest.of(0, n)} で常に先頭ページを返すため、
     * 呼び出し側でカーソルをメモリ上フィルタしても DB は毎回同じ行を返し続け
     * 2 ページ目以降が実質空になる欠陥（根治対象）があった。本メソッドはその根治として
     * 以下をすべて SQL に含める:</p>
     * <ul>
     *   <li>{@code cursorId}（{@code o.id > :cursorId}）— カーソルを SQL へ降ろす</li>
     *   <li>可視性（{@code visibility = PUBLIC OR o.id IN :memberOrgIds}）—
     *       呼び出し者が直接所属する組織 ID 集合は
     *       {@link com.mannschaft.app.role.repository.UserRoleRepository#findOrganizationIdsByUserId}
     *       で事前取得して渡す</li>
     *   <li>{@code ORDER BY o.id ASC} — 明示的な順序保証（カーソルの前提）</li>
     * </ul>
     *
     * <p><b>空コレクションの罠</b>: {@code memberOrgIds} が空だと JPQL の {@code IN ()} は
     * 構文エラーになる。呼び出し側（{@code OrganizationHierarchyService}）は所属組織 0 件の
     * 場合、実在しない組織 ID を持たないセンチネル値（{@code -1L}）1件のみを含むリストに
     * 差し替えて渡すこと（PUBLIC 判定はこの条件と OR で独立しているため、所属 0 件でも
     * PUBLIC な子は正しく見える）。</p>
     *
     * <p>呼び出し側は {@code Pageable} で {@code pageSize + 1} 件を要求し、
     * 「戻り件数が {@code pageSize + 1} を満たすか」で {@code hasNext} を判定する
     * （可視性フィルタ後件数ではなく DB 取得件数で判定することで、非公開の子が混じって
     * 可視件数が pageSize 未満になっても偽陰性で打ち切られない）。</p>
     *
     * @param parentId    親組織 ID
     * @param cursorId    カーソル（このID より大きい行のみ取得。null の場合は先頭から）
     * @param memberOrgIds 呼び出し者が直接所属する組織 ID 集合（空不可。0件時はセンチネル必須）
     * @param pageable    ページング情報（{@code pageSize + 1} 件を要求すること）
     * @return カーソル・可視性・ID 昇順をすべて満たす子組織一覧
     */
    @Query("""
            SELECT o FROM OrganizationEntity o
            WHERE o.parentOrganizationId = :parentId
              AND (:cursorId IS NULL OR o.id > :cursorId)
              AND o.lifecycleStatus = com.mannschaft.app.organization.entity.OrganizationEntity.LifecycleStatus.ACTIVE
              AND (o.visibility = com.mannschaft.app.organization.entity.OrganizationEntity.Visibility.PUBLIC
                   OR o.id IN :memberOrgIds)
            ORDER BY o.id ASC
            """)
    List<OrganizationEntity> findChildrenPage(
            @Param("parentId") Long parentId,
            @Param("cursorId") Long cursorId,
            @Param("memberOrgIds") Collection<Long> memberOrgIds,
            Pageable pageable);

    /**
     * 複数IDを一括取得（祖先チェーンを1回の SQL でまとめて取得する用途）。
     */
    List<OrganizationEntity> findByIdInAndDeletedAtIsNull(Collection<Long> ids);

    // ========================================================================
    // F00 ContentVisibilityResolver 基盤拡張 (Phase A-3b)
    //
    // MembershipBatchQueryService.snapshotForUser から §11.6 親 ORG 連鎖チェック
    // のために利用される。設計書 docs/features/F00_content_visibility_resolver.md §11.6 参照。
    // ========================================================================

    /**
     * 指定 ID 集合のうち、非アクティブな組織 ID を返す（§11.6 親 ORG 連鎖判定用）。
     *
     * <p>「非アクティブ」の定義: 現状は {@code deleted_at IS NOT NULL}（論理削除済み）のみ。
     * 将来 {@code SUSPENDED} 列が追加されたら本クエリの WHERE 句に OR 条件を追加すれば
     * 上位の {@link com.mannschaft.app.common.visibility.MembershipBatchQueryService}
     * は無改修で追従する。</p>
     *
     * <p>{@code @SQLRestriction("deleted_at IS NULL")} を回避するため native query を使う。
     * 入力集合が空のときは Spring Data の IN 句で例外となるため呼び出し側でガード必須
     * （{@code MembershipBatchQueryService} 側でガード済み）。</p>
     *
     * @param ids 対象組織 ID 集合（非空）
     * @return 非アクティブな組織 ID のリスト
     */
    @Query(value = "SELECT id FROM organizations WHERE id IN (:ids) AND deleted_at IS NOT NULL",
           nativeQuery = true)
    List<Long> findInactiveIdsByIdIn(@Param("ids") Collection<Long> ids);

    // ========================================================================
    // F00 Phase D-δ: OrganizationVisibilityResolver 用 Projection 一括取得
    //
    // ContentVisibilityChecker.canView(ReferenceType.ORGANIZATION, ...) が
    // OrganizationVisibilityResolver 経由でこのクエリを呼び出す。
    // 設計書: docs/features/F00_content_visibility_resolver.md §4.6 / §7.5。
    // ========================================================================

    /**
     * F00 Phase D-δ: 可視性判定用 Projection を ID 集合で一括取得する。
     *
     * <p>{@code @SQLRestriction("deleted_at IS NULL")} が適用された通常のクエリとは異なり、
     * 本クエリでは {@code archivedAt} / {@code deletedAt} を射影することで
     * {@link com.mannschaft.app.common.visibility.ContentStatus} への正規化を Resolver 側で
     * 行えるようにしている。論理削除済行は {@code @SQLRestriction} により通常は除外されるため、
     * {@code deletedAt != null} ケースは主にフラグ不整合の保険として機能する。</p>
     *
     * @param ids 取得対象の組織 ID 集合
     * @return 実存する {@link OrganizationVisibilityProjection} の List
     */
    @Query("SELECT new com.mannschaft.app.organization.visibility.OrganizationVisibilityProjection(" +
           "o.id, o.id, o.visibility, o.archivedAt, o.deletedAt) " +
           "FROM OrganizationEntity o WHERE o.id IN :ids")
    List<OrganizationVisibilityProjection> findVisibilityProjectionsByIdIn(@Param("ids") Collection<Long> ids);

    /**
     * F19.1 Phase 1 Foundation: 未ログイン公開ページ用に PUBLIC 組織を取得する。
     *
     * <p>{@code visibility = PUBLIC} かつ未論理削除・未アーカイブの組織のみ返す。
     * {@code @SQLRestriction("deleted_at IS NULL")} が適用されるため WHERE では
     * 明示的に {@code archivedAt IS NULL} と visibility を絞り込む。</p>
     *
     * <p>F19.1 Phase 2 以降の公開ページ系 Query Service
     * （{@code PublicPostQueryService} 等）から呼ばれる横断利用向け。</p>
     *
     * <p>設計書: docs/features/F19.1_public_pages_identity_disclosure.md §5.1 / §7.6</p>
     *
     * @param id 対象組織ID
     * @return PUBLIC かつアクティブな組織。条件を満たさない場合は空。
     */
    @Query("SELECT o FROM OrganizationEntity o " +
           "WHERE o.id = :id " +
           "AND o.visibility = com.mannschaft.app.organization.entity.OrganizationEntity.Visibility.PUBLIC " +
           "AND o.lifecycleStatus = com.mannschaft.app.organization.entity.OrganizationEntity.LifecycleStatus.ACTIVE " +
           "AND o.archivedAt IS NULL")
    Optional<OrganizationEntity> findPublicOrganizationById(@Param("id") Long id);

    /**
     * 公開組織ページ API（{@code GET /api/v1/public/organizations/{slug}}）用に、
     * slug で PUBLIC 組織を取得する。
     *
     * <p>判定条件は {@link #findPublicOrganizationById(Long)} と同一（PUBLIC・ACTIVE・未 archive・
     * 未論理削除）。条件を満たさない場合は不在と区別せず空を返す（存在オラクル対策）。</p>
     *
     * @param slug 組織の slug
     * @return PUBLIC かつアクティブな組織。条件を満たさない場合は空。
     */
    @Query("SELECT o FROM OrganizationEntity o " +
           "WHERE o.slug = :slug " +
           "AND o.visibility = com.mannschaft.app.organization.entity.OrganizationEntity.Visibility.PUBLIC " +
           "AND o.lifecycleStatus = com.mannschaft.app.organization.entity.OrganizationEntity.LifecycleStatus.ACTIVE " +
           "AND o.archivedAt IS NULL")
    Optional<OrganizationEntity> findPublicOrganizationBySlug(@Param("slug") String slug);

    /**
     * 公開ページのリンク生成用に、PUBLIC 組織を ID 群で一括取得する。
     * 判定条件は {@link #findPublicOrganizationById(Long)} と同一。条件を満たさない組織は結果に含まれない。
     */
    @Query("SELECT o FROM OrganizationEntity o " +
           "WHERE o.id IN :ids " +
           "AND o.visibility = com.mannschaft.app.organization.entity.OrganizationEntity.Visibility.PUBLIC " +
           "AND o.lifecycleStatus = com.mannschaft.app.organization.entity.OrganizationEntity.LifecycleStatus.ACTIVE " +
           "AND o.archivedAt IS NULL")
    List<OrganizationEntity> findPublicOrganizationsByIds(@Param("ids") Collection<Long> ids);

    /**
     * F19.1 Phase 3 sitemap.xml 用: PUBLIC かつ未アーカイブの組織を全件取得する。
     *
     * <p>{@code @SQLRestriction("deleted_at IS NULL")} により論理削除済みは自動除外される。</p>
     *
     * <p>設計書: docs/features/F19.1_public_pages_identity_disclosure.md §9.2</p>
     */
    @Query("SELECT o FROM OrganizationEntity o " +
           "WHERE o.visibility = com.mannschaft.app.organization.entity.OrganizationEntity.Visibility.PUBLIC " +
           "AND o.lifecycleStatus = com.mannschaft.app.organization.entity.OrganizationEntity.LifecycleStatus.ACTIVE " +
           "AND o.archivedAt IS NULL " +
           "ORDER BY o.id ASC")
    List<OrganizationEntity> findAllPublicOrganizations();

    /**
     * F19.1 Phase 4 公開組織検索: keyword / prefecture でフィルタリングして PUBLIC 組織をページ取得する。
     *
     * <p>認証不要の横断検索のため、{@code AbstractTenantAwareRepository} は継承しない
     * （CLAUDE.md アーキテクチャ原則 7 の「公開横断検索」例外）。</p>
     *
     * <p>{@code @SQLRestriction("deleted_at IS NULL")} により論理削除済みは自動除外される。
     * {@code archivedAt IS NULL} を明示的に追加して archived も除外する。</p>
     *
     * @param keyword    組織名・説明の部分一致キーワード（null の場合は絞り込みなし）
     * @param prefecture 都道府県名の完全一致（null の場合は絞り込みなし）
     * @param onlyAccepting TRUE ならチームからの加盟申請を受け付けている組織だけ（F01.2.1 §10.1）。
     *                      null は絞り込みなし
     * @param pageable   ページング情報
     * @return PUBLIC かつアクティブな組織のページ
     */
    @Query("""
            SELECT o FROM OrganizationEntity o
            WHERE o.visibility = com.mannschaft.app.organization.entity.OrganizationEntity.Visibility.PUBLIC
              AND o.lifecycleStatus = com.mannschaft.app.organization.entity.OrganizationEntity.LifecycleStatus.ACTIVE
              AND o.archivedAt IS NULL
              AND (:keyword IS NULL OR o.name LIKE %:keyword% OR o.nameKana LIKE %:keyword%)
              AND (:prefecture IS NULL OR o.prefecture = :prefecture)
              AND (:onlyAccepting IS NULL OR o.teamApplicationEnabled = TRUE)
            """)
    Page<OrganizationEntity> searchPublicOrganizations(
            @Param("keyword") String keyword,
            @Param("prefecture") String prefecture,
            @Param("onlyAccepting") Boolean onlyAccepting,
            Pageable pageable);

    // ========================================================================
    // F19.1 Phase 5: supporter_name_disclosure メトリクス計算用
    // ========================================================================

    /**
     * F19.1 Phase 5: PUBLIC かつ未削除組織のうち REAL_NAME モード有効の件数を返す。
     *
     * <p>Gauge 計算（REAL_NAME 有効率）の分子として使用する。
     * 設計書: docs/features/F19.1_public_pages_identity_disclosure.md §6</p>
     *
     * @return supporter_name_disclosure = 'REAL_NAME' かつ visibility = PUBLIC かつ未削除の件数
     */
    @Query("""
            SELECT COUNT(o) FROM OrganizationEntity o
            WHERE o.visibility = com.mannschaft.app.organization.entity.OrganizationEntity.Visibility.PUBLIC
              AND o.lifecycleStatus = com.mannschaft.app.organization.entity.OrganizationEntity.LifecycleStatus.ACTIVE
              AND o.deletedAt IS NULL
              AND o.supporterNameDisclosure
                  = com.mannschaft.app.publicview.enums.NameDisclosureMode.REAL_NAME
            """)
    long countPublicOrganizationsWithRealName();

    /**
     * F19.1 Phase 5: PUBLIC かつ未削除組織の総件数を返す。
     *
     * <p>Gauge 計算（REAL_NAME 有効率）の分母として使用する。</p>
     *
     * @return visibility = PUBLIC かつ未削除の件数
     */
    @Query("""
            SELECT COUNT(o) FROM OrganizationEntity o
            WHERE o.visibility = com.mannschaft.app.organization.entity.OrganizationEntity.Visibility.PUBLIC
              AND o.lifecycleStatus = com.mannschaft.app.organization.entity.OrganizationEntity.LifecycleStatus.ACTIVE
              AND o.deletedAt IS NULL
            """)
    long countPublicOrganizations();

    /**
     * 指定組織の作成日時（{@code created_at}）を返す。
     *
     * <p>F20.3 ベータ特典の TEAM_ORG {@code membershipTenureDays} メトリクス（スコープ自体の
     * 作成日からの経過日数・設計書 F20.3 02 §2）。scalar（{@code LocalDateTime}）を返すため、
     * 呼び出し側（{@code billing.beta.MembershipQueryService}）は {@code OrganizationEntity} に
     * 依存しない（クロスドメイン Entity 参照 D-1 を回避）。</p>
     */
    @Query("SELECT o.createdAt FROM OrganizationEntity o WHERE o.id = :orgId AND o.deletedAt IS NULL")
    Optional<java.time.LocalDateTime> findCreatedAtById(@Param("orgId") Long orgId);

    /**
     * F20.3 ベータ特典 付与候補 dry-run（設計書 02 §4.5）用: アクティブ（未削除・未アーカイブ）な
     * 組織 ID をページで返す。
     *
     * <p>{@code @SQLRestriction("deleted_at IS NULL")} により論理削除済みは自動除外される。scalar
     * （{@code Long}）を返すため、呼び出し側（{@code billing.beta.BetaPerkCandidateService}）は
     * {@code OrganizationEntity} に依存しない（クロスドメイン Entity 参照 D-1 を回避）。表示名は
     * {@link #findNameMapByIdIn(Collection)} で一括解決する。</p>
     */
    @Query("SELECT o.id FROM OrganizationEntity o WHERE o.archivedAt IS NULL ORDER BY o.id ASC")
    Page<Long> findActiveOrgIdsForBeta(Pageable pageable);

    /**
     * 複数の組織（根）について、配信母集団の<b>スコープ集合</b>（根を含む全子孫組織 ＋ それらの配下 ACTIVE チーム）を
     * <b>1 クエリ</b>で返す（名無しさん第1弾 CMP-261222-2300 / マスター裁定 R5）。
     *
     * <p>展開規約は {@code UserRoleRepository#findDistributionUserIdsForOrganizationRecursive} の
     * org_tree（{@code deleted_at IS NULL} の子孫組織を {@code :maxDepth} まで）と配下チーム
     * （{@code team_org_memberships.status = 'ACTIVE'}）の定義を 1 対 1 で共有する。異なるのは、
     * 母集団の「人」ではなく「スコープ」を根ごとに返す点だけである。人の在籍（memberships）は、
     * 呼び出し側が返ったスコープ集合へまとめて 1 本で確かめる（行ごとに引かない）。</p>
     *
     * <p>呼び出し側は {@code rootOrgIds} が空のときは本メソッドを呼ばないこと（空 IN () 回避・SQL 0 回）。</p>
     *
     * @param rootOrgIds 根となる組織 ID 集合（空集合で呼ばないこと）
     * @param maxDepth   再帰展開の最大深さ（サイクル防止上限・通常 32）
     * @return 根組織 ID × スコープ種別（ORGANIZATION / TEAM）× スコープ ID
     */
    @Query(value =
            "WITH RECURSIVE org_tree (root_id, id, depth) AS ( " +
            "    SELECT o.id, o.id, 0 FROM organizations o " +
            "      WHERE o.id IN (:rootOrgIds) AND o.deleted_at IS NULL " +
            "  UNION ALL " +
            "    SELECT p.root_id, c.id, p.depth + 1 FROM organizations c " +
            "      JOIN org_tree p ON c.parent_organization_id = p.id " +
            "      WHERE c.deleted_at IS NULL AND p.depth < :maxDepth " +
            ") " +
            "SELECT t.root_id AS rootOrgId, 'ORGANIZATION' AS scopeType, t.id AS scopeId FROM org_tree t " +
            "UNION " +
            "SELECT t2.root_id AS rootOrgId, 'TEAM' AS scopeType, tom.team_id AS scopeId FROM org_tree t2 " +
            "  JOIN team_org_memberships tom ON tom.organization_id = t2.id AND tom.status = 'ACTIVE'",
            nativeQuery = true)
    List<OrgDistributionScopeRow> findOrgDistributionScopesByRoots(
            @Param("rootOrgIds") Collection<Long> rootOrgIds,
            @Param("maxDepth") int maxDepth);

    /** {@link #findOrgDistributionScopesByRoots} の射影（根組織 × スコープ）。 */
    interface OrgDistributionScopeRow {

        /** 配下ツリーの根となる組織の ID。 */
        Long getRootOrgId();

        /** スコープ種別（{@code ORGANIZATION} / {@code TEAM}）。 */
        String getScopeType();

        /** スコープ ID（組織 ID またはチーム ID）。 */
        Long getScopeId();
    }
}
