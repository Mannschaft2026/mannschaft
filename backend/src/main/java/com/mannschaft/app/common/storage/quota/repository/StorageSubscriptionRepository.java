package com.mannschaft.app.common.storage.quota.repository;

import com.mannschaft.app.common.storage.quota.entity.StorageSubscriptionEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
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
     * 既定プランの契約を、同じスコープの行が既にあれば何もせずに INSERT する（CMP-261217-0206 S-2。戻り値は影響行数）。
     *
     * <p><b>スタブ（CMP-261217-0206 第 1 陣・試練のために置いた）</b>。第 3 陣で
     * {@code @Modifying @Query(nativeQuery = true)} の {@code INSERT … ON DUPLICATE KEY UPDATE id = id} に置き換える。</p>
     */
    default int insertDefaultIfAbsent(String scopeType, Long scopeId, Long planId, LocalDateTime now) {
        throw new UnsupportedOperationException("CMP-261217-0206 第 3 陣で実装する（試練のためのスタブ）");
    }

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
}
