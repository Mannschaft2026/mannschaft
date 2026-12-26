package com.mannschaft.app.common.storage.quota.repository;

import com.mannschaft.app.common.storage.quota.entity.StorageSubscriptionEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * F13 ストレージサブスクリプションのリポジトリ。
 *
 * <p>使用量更新時は {@link #findForUpdate} で悲観ロックを取り、複数同時アップロード時の
 * lost update を防止する。</p>
 */
public interface StorageSubscriptionRepository extends JpaRepository<StorageSubscriptionEntity, Long> {

    /**
     * スコープで検索（読み取りのみ）。
     */
    Optional<StorageSubscriptionEntity> findByScopeTypeAndScopeId(String scopeType, Long scopeId);

    /**
     * スコープの契約があるか（Entity を読み込まない存在確認）。
     *
     * <p>続けて {@link #findForUpdate} でロックして読む処理の前に使う。{@link #findByScopeTypeAndScopeId} で先に
     * 読むと Entity が永続化コンテキストに載り、後続の {@link #findForUpdate} がロック前の古い状態を返す。</p>
     */
    boolean existsByScopeTypeAndScopeId(String scopeType, Long scopeId);

    /**
     * 同一 scope_type の複数 scope_id をまとめて取得する（使用量参照の一括取得・N+1 回避）。
     *
     * <p>{@code GET /api/v1/me/storage/usage} が本人の所属スコープ群の subscription を一括取得するために使う。
     * 未作成スコープは結果に含まれない（呼び出し側で 0 埋めする）。{@code scopeIds} が空の場合は呼び出し側で
     * 本メソッドを呼ばずに空リスト扱いとすること（空 {@code IN} 句を避ける）。</p>
     */
    List<StorageSubscriptionEntity> findByScopeTypeAndScopeIdIn(String scopeType, Collection<Long> scopeIds);

    /**
     * スコープで検索（悲観ロック取得。{@code recordUpload} / {@code recordDeletion} 用）。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM StorageSubscriptionEntity s "
            + "WHERE s.scopeType = :scopeType AND s.scopeId = :scopeId")
    Optional<StorageSubscriptionEntity> findForUpdate(
            @Param("scopeType") String scopeType,
            @Param("scopeId") Long scopeId);

    /**
     * 既定プランの契約を、同じスコープの行が既にあれば何もせずに INSERT する（CMP-261217-0206 S-2）。
     *
     * <p>一意制約 {@code uq_ss_scope (scope_type, scope_id)} に衝突解決させる。相手が先に INSERT していれば、
     * 衝突は例外にならず何もしない更新（{@code id = id}）で終わる。相手の INSERT が未コミットなら、一意キーで
     * 相手のコミットを待ってから同じく何もしない。一意制約違反を例外にしないので、失敗した flush の後の
     * セッションを使い続ける問題や、外側の取引を rollback-only にする問題が起きない。
     * {@code INSERT IGNORE} は一意キー以外のエラー（NOT NULL 違反など）まで警告に下げるので使わない。</p>
     *
     * <p>続けて {@link #findForUpdate}（ロックを掛けた読み取り）で行を取り直すこと。REPEATABLE READ の素の SELECT
     * では、相手がコミットした行がスナップショットに見えないことがある。</p>
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープ ID
     * @param planId    既定プランの ID
     * @param now       作成・更新日時
     * @return 影響行数（1 = 作った、0 = 既にあった）
     */
    @Modifying
    @Query(value = "INSERT INTO storage_subscriptions "
            + "(scope_type, scope_id, plan_id, used_bytes, file_count, created_at, updated_at) "
            + "VALUES (:scopeType, :scopeId, :planId, 0, 0, :now, :now) "
            + "ON DUPLICATE KEY UPDATE id = id",
            nativeQuery = true)
    int insertDefaultIfAbsent(@Param("scopeType") String scopeType,
                              @Param("scopeId") Long scopeId,
                              @Param("planId") Long planId,
                              @Param("now") LocalDateTime now);

    /**
     * 全サブスクリプションを id 昇順の<b>キーセットページング</b>で取得する
     * （F13 週次ドリフト検出バッチ用）。
     *
     * <p>本クエリに絞り込み条件は無く、ドリフト修正を行っても対象母集合は縮まないため、
     * ページ0固定でのドレインは無限ループになる。カーソル（前回ページの最終 id）を
     * 必ず前進させること。</p>
     *
     * @param cursor   前回ページの最終 id（初回は 0）
     * @param pageable ページング情報（サイズのみ使用。ソートは本クエリで固定）
     * @return id 昇順のサブスクリプション一覧（該当なしは空リスト）
     */
    @Query("SELECT s FROM StorageSubscriptionEntity s WHERE s.id > :cursor ORDER BY s.id ASC")
    List<StorageSubscriptionEntity> findAllAfterId(@Param("cursor") Long cursor, Pageable pageable);

    /**
     * 運営向けの全スコープの使用状況（使用率または使用量の降順）。
     *
     * <p>プランは論理削除済みでも結合する（native なので {@code @SQLRestriction} が掛からず、行が落ちない）。
     * 無料枠 0 は使用率 0 として扱い、ゼロ除算を避ける。同じ値の行は id で順序を固定する。</p>
     *
     * @param scopeType 絞り込む種別（null なら全種別）
     * @param overOnly  使用量が無料枠を超える行だけにする
     * @param sortKey   {@code USAGE_RATE} または {@code USED_BYTES}
     */
    @Query(value = "SELECT s.scope_type AS scopeType, s.scope_id AS scopeId, s.plan_id AS planId, "
            + "p.name AS planName, s.used_bytes AS usedBytes, s.file_count AS fileCount, "
            + "COALESCE(p.included_bytes, 0) AS includedBytes "
            + "FROM storage_subscriptions s LEFT JOIN storage_plans p ON p.id = s.plan_id "
            + "WHERE (:scopeType IS NULL OR s.scope_type = :scopeType) "
            + "AND (:overOnly = FALSE OR s.used_bytes > COALESCE(p.included_bytes, 0)) "
            + "ORDER BY CASE WHEN :sortKey = 'USED_BYTES' THEN s.used_bytes "
            + "WHEN p.included_bytes > 0 THEN s.used_bytes * 1.0E0 / p.included_bytes ELSE 0 END DESC, s.id ASC",
            countQuery = "SELECT COUNT(*) FROM storage_subscriptions s "
                    + "LEFT JOIN storage_plans p ON p.id = s.plan_id "
                    + "WHERE (:scopeType IS NULL OR s.scope_type = :scopeType) "
                    + "AND (:overOnly = FALSE OR s.used_bytes > COALESCE(p.included_bytes, 0))",
            nativeQuery = true)
    Page<UsageRow> findUsagePage(@Param("scopeType") String scopeType,
                                 @Param("overOnly") boolean overOnly,
                                 @Param("sortKey") String sortKey,
                                 Pageable pageable);

    /** {@link #findUsagePage} の 1 行。 */
    interface UsageRow {
        String getScopeType();

        Long getScopeId();

        Long getPlanId();

        String getPlanName();

        Long getUsedBytes();

        Integer getFileCount();

        Long getIncludedBytes();
    }
}
