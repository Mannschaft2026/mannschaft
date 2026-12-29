package com.mannschaft.app.circulation.repository;

import com.mannschaft.app.circulation.CirculationStatus;
import com.mannschaft.app.circulation.entity.CirculationDocumentEntity;
import com.mannschaft.app.circulation.visibility.CirculationDocumentVisibilityProjection;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 回覧文書リポジトリ。
 */
public interface CirculationDocumentRepository extends JpaRepository<CirculationDocumentEntity, Long> {

    /** 指定状態のいずれかの未削除回覧文書が存在するか（{@code CirculationPublicationStatusService} 用）。 */
    boolean existsByIdAndStatusIn(Long id, Collection<CirculationStatus> statuses);

    /** 指定 ID のうち、指定状態のいずれかの未削除回覧文書の ID（{@code CirculationPublicationStatusService} の一括判定用）。 */
    @Query("SELECT d.id FROM CirculationDocumentEntity d WHERE d.id IN :ids AND d.status IN :statuses")
    List<Long> findIdsByIdInAndStatusIn(@Param("ids") Collection<Long> ids,
            @Param("statuses") Collection<CirculationStatus> statuses);

    /**
     * スコープ指定で、閲覧者が読める文書をページング取得する（CMP-261126-2258 / CMP-261206-0222）。
     *
     * <p>条件は {@code CirculationReadAccess}（読めるかの唯一の定義）を SQL に写したもの:
     * 作成者本人、スコープの管理権限者（{@code :canManage}。下書きを含む）、下書き以外であて先。
     * {@code :canManage} は呼び出し側が閲覧者×スコープで 1 回だけ判定して渡す。SYSTEM_ADMIN を特別扱いしない
     * （戦役 Z-A PR4。所属の無い SYSTEM_ADMIN は非あて先と同一。docs/security/03 §3.6）。
     * 除外は WHERE 句で行うため、ページング総数も読めるものだけで数えられ、行ごとの追加クエリ（N+1）も増えない。</p>
     */
    @Query("""
            SELECT d FROM CirculationDocumentEntity d
            WHERE d.scopeType = :scopeType AND d.scopeId = :scopeId
              AND (d.createdBy = :viewerId OR :canManage = TRUE
                   OR (d.status <> com.mannschaft.app.circulation.CirculationStatus.DRAFT
                       AND EXISTS (SELECT 1 FROM CirculationRecipientEntity r
                                   WHERE r.documentId = d.id AND r.userId = :viewerId)))
            ORDER BY d.createdAt DESC
            """)
    Page<CirculationDocumentEntity> findReadableByScope(
            @Param("scopeType") String scopeType, @Param("scopeId") Long scopeId,
            @Param("viewerId") Long viewerId, @Param("canManage") boolean canManage,
            Pageable pageable);

    /**
     * スコープとステータス指定で、閲覧者が読める文書をページング取得する（CMP-261126-2258 / CMP-261206-0222）。
     * 読める条件は {@link #findReadableByScope} と同一。{@code status = DRAFT} を指定しても、作成者本人・管理権限者以外には
     * 他人の下書きを返さない。
     */
    @Query("""
            SELECT d FROM CirculationDocumentEntity d
            WHERE d.scopeType = :scopeType AND d.scopeId = :scopeId AND d.status = :status
              AND (d.createdBy = :viewerId OR :canManage = TRUE
                   OR (d.status <> com.mannschaft.app.circulation.CirculationStatus.DRAFT
                       AND EXISTS (SELECT 1 FROM CirculationRecipientEntity r
                                   WHERE r.documentId = d.id AND r.userId = :viewerId)))
            ORDER BY d.createdAt DESC
            """)
    Page<CirculationDocumentEntity> findReadableByScopeAndStatus(
            @Param("scopeType") String scopeType, @Param("scopeId") Long scopeId,
            @Param("status") CirculationStatus status, @Param("viewerId") Long viewerId,
            @Param("canManage") boolean canManage,
            Pageable pageable);

    /** 指定作成者の、スコープ内ステータス別件数（統計の下書き件数を、管理権限のない閲覧者には本人分に限るため）。 */
    long countByScopeTypeAndScopeIdAndStatusAndCreatedBy(
            String scopeType, Long scopeId, CirculationStatus status, Long createdBy);

    /**
     * 文書の行を悲観ロックして取得する（CMP-261227-0758）。
     *
     * <p>本文更新・配布開始・取消・文書削除・あて先の増減・添付の登録（コピー前の事前検査を含む）と削除・押印の
     * スキップと訂正は、トランザクションの
     * <b>最初の照会</b>として呼ぶこと。先に同じトランザクションで文書を読んでいると、待機中に確定した変更が
     * 永続化コンテキストの古い値に隠れる。ロックの順は 文書 → あて先・添付 → storage_acls → 容量の契約行。</p>
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT d FROM CirculationDocumentEntity d WHERE d.id = :id")
    Optional<CirculationDocumentEntity> findByIdForUpdate(@Param("id") Long id);

    /**
     * IDとスコープで文書を取得する。
     */
    Optional<CirculationDocumentEntity> findByIdAndScopeTypeAndScopeId(
            Long id, String scopeType, Long scopeId);

    /**
     * 作成者IDで文書をページング取得する。
     */
    Page<CirculationDocumentEntity> findByCreatedByOrderByCreatedAtDesc(Long createdBy, Pageable pageable);

    /**
     * スコープ指定でステータス別件数を取得する。
     */
    long countByScopeTypeAndScopeIdAndStatus(String scopeType, Long scopeId, CirculationStatus status);

    /**
     * F00 共通可視性基盤 — {@link CirculationDocumentVisibilityProjection} を 1 SQL でバルク取得する。
     *
     * <p>設計書: {@code docs/features/F00_content_visibility_resolver.md} §4.6 / §6.3.2 工程 6。</p>
     *
     * <p>{@link CirculationDocumentEntity} の {@code @SQLRestriction("deleted_at IS NULL")} により論理削除済の
     * 行は自動的に除外されるため、明示の WHERE 句は不要。本メソッドは Resolver の
     * {@code AbstractContentVisibilityResolver#loadProjections} からのみ呼ばれ、戻り値の順序は保証しない。</p>
     *
     * @param ids 取得対象 circulation_documents.id 集合（空の場合は空 List を返す）
     * @return 実存する回覧文書の Projection リスト
     */
    @Query("""
            SELECT new com.mannschaft.app.circulation.visibility.CirculationDocumentVisibilityProjection(
                d.id,
                d.scopeType,
                d.scopeId,
                d.createdBy,
                d.status)
            FROM CirculationDocumentEntity d
            WHERE d.id IN :ids
            """)
    List<CirculationDocumentVisibilityProjection> findVisibilityProjectionsByIdIn(
            @Param("ids") Collection<Long> ids);
}
