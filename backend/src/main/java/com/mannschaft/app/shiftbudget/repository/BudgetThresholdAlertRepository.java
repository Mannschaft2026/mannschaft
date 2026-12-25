package com.mannschaft.app.shiftbudget.repository;

import com.mannschaft.app.shiftbudget.entity.BudgetThresholdAlertEntity;
import org.springframework.data.domain.Pageable;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * F08.7 シフト予算 閾値超過警告リポジトリ。
 *
 * <p>設計書 F08.7 (v1.2) §5.5 / §6.2.5 に準拠。</p>
 *
 * <p>主用途:</p>
 * <ul>
 *   <li>同一 (allocation, threshold) ペアの重複発火防止 ({@link #findByAllocationIdAndThresholdPercent})</li>
 *   <li>未承認警告の組織スコープ絞り込み ({@link #findUnacknowledgedByOrg})</li>
 * </ul>
 */
@Repository
public interface BudgetThresholdAlertRepository
        extends JpaRepository<BudgetThresholdAlertEntity, Long> {

    /**
     * 組織に属する警告だけを排他ロック付きで読む（並行 acknowledge を直列化し、先着の確認を読み直して判定する。
     * CMP-260910-1607 ③）。
     *
     * <p>所属 allocation の {@code organization_id} 一致を同じ SELECT 内で絞り込むため、他組織の警告の行は
     * ロックされない（組織境界を越えた待ち合わせ・ロック競合を起こさない）。</p>
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM BudgetThresholdAlertEntity a WHERE a.id = :id AND EXISTS ("
            + "SELECT 1 FROM ShiftBudgetAllocationEntity s WHERE s.id = a.allocationId "
            + "AND s.organizationId = :organizationId AND s.deletedAt IS NULL)")
    Optional<BudgetThresholdAlertEntity> findByIdAndOrganizationIdForUpdate(
            @Param("id") Long id, @Param("organizationId") Long organizationId);

    /**
     * 同一 (allocation, threshold) ペアでの既存警告を検索する。
     *
     * <p>UNIQUE (allocation_id, threshold_percent) 制約により最大 1 件。
     * 警告発火時の重複防止に使用する（既存ありなら追加 INSERT を抑止）。</p>
     */
    Optional<BudgetThresholdAlertEntity> findByAllocationIdAndThresholdPercent(
            Long allocationId, Integer thresholdPercent);

    /** 公開処理が発火時に固定した宛先をID順で読む。 */
    @Query(value = """
            SELECT DISTINCT recipient.user_id
              FROM budget_threshold_alerts alert
              JOIN JSON_TABLE(alert.notified_user_ids, '$[*]' COLUMNS (user_id BIGINT PATH '$')) recipient
             WHERE alert.id = :alertId AND alert.publication_owned = TRUE AND recipient.user_id > :cursor
             ORDER BY recipient.user_id
             LIMIT :limit
            """, nativeQuery = true)
    List<Long> findPublicationRecipients(@Param("alertId") long alertId, @Param("cursor") long cursor,
                                         @Param("limit") int limit);

    /**
     * 組織スコープで未承認警告（{@code acknowledged_at IS NULL}）を取得する。
     *
     * <p>設計書 §6.2.5 / API #9 に対応する一覧クエリ。
     * {@code shift_budget_allocations} を JOIN して {@code organization_id} で絞り込む。
     * 並び順は {@code triggered_at DESC}（新しい警告ほど上）。</p>
     */
    @Query("SELECT a FROM BudgetThresholdAlertEntity a "
            + "WHERE a.acknowledgedAt IS NULL "
            + "  AND a.allocationId IN ("
            + "      SELECT alloc.id FROM ShiftBudgetAllocationEntity alloc "
            + "      WHERE alloc.organizationId = :organizationId "
            + "        AND alloc.deletedAt IS NULL"
            + "  ) "
            + "ORDER BY a.triggeredAt DESC")
    List<BudgetThresholdAlertEntity> findUnacknowledgedByOrg(
            @Param("organizationId") Long organizationId,
            Pageable pageable);

    /**
     * 指定 allocation の警告を {@code triggered_at DESC} で全件取得する（Phase 9-δ 第3段追加）。
     *
     * <p>消化サマリの {@code alerts} フィールドに使用。承認済 / 未承認の両方を含めて返す
     * （消化サマリ画面で時系列に全履歴を表示するため）。</p>
     *
     * <p>多テナント分離は呼出側 Service が allocation の組織検証を済ませた後で呼ぶ前提。
     * 当該 allocation 配下のレコードしか返らないため、本メソッド単独で organization 絞込は不要。</p>
     */
    List<BudgetThresholdAlertEntity> findByAllocationIdOrderByTriggeredAtDesc(Long allocationId);

    /**
     * 警告へワークフロー申請 ID を書き戻す（CMP-260909-2152 β2）。未設定か同じ申請のときだけ書く条件付き UPDATE。
     *
     * <p>ワークフローの起動は警告の INSERT とは別に TX の外で行うため、書き戻しは別 TX で行う。並行・重複の起動が
     * 同じ申請（連携元ごとに 1 件）を返しても結果は同じで、別の申請で上書きしない。</p>
     *
     * @return 更新行数（0 なら別の申請が書き戻し済み、または警告が不在）
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE BudgetThresholdAlertEntity a SET a.workflowRequestId = :requestId WHERE a.id = :alertId "
            + "AND (a.workflowRequestId IS NULL OR a.workflowRequestId = :requestId)")
    int linkWorkflowRequestIfUnset(@Param("alertId") Long alertId, @Param("requestId") Long requestId);
}
