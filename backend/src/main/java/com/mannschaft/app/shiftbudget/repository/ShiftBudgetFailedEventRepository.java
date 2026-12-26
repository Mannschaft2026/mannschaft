package com.mannschaft.app.shiftbudget.repository;

import com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventStatus;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetFailedEventEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * F08.7 Phase 10-β: 失敗イベントリポジトリ。
 *
 * <p>用途:</p>
 * <ul>
 *   <li>{@link #findRetryablePending} —
 *       リトライバッチ用。PENDING/RETRYING かつ最終リトライから {@code threshold} 経過、
 *       または未着手 (last_retried_at IS NULL) の行を抽出</li>
 *   <li>{@link #findByOrganizationId} — 管理 API（一覧）用</li>
 *   <li>{@link #findByOrganizationIdAndStatus} — 管理 API（status 絞り込み）用</li>
 * </ul>
 */
@Repository
public interface ShiftBudgetFailedEventRepository extends JpaRepository<ShiftBudgetFailedEventEntity, Long> {

    /** 再試行・手動補正に使う最新行を同じトランザクション内で排他取得する。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT e FROM ShiftBudgetFailedEventEntity e WHERE e.id = :id AND e.organizationId = :organizationId")
    Optional<ShiftBudgetFailedEventEntity> findForUpdate(
            @Param("id") Long id, @Param("organizationId") Long organizationId);

    /** 再試行の着手・結果記録（CMP-260909-2152 β2）で、最新行を同じトランザクション内で排他取得する。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT e FROM ShiftBudgetFailedEventEntity e WHERE e.id = :id")
    Optional<ShiftBudgetFailedEventEntity> findByIdForUpdate(@Param("id") Long id);

    /** 未着手（PENDING かつ retry_count 0）の行だけを削除する。 */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("DELETE FROM ShiftBudgetFailedEventEntity e WHERE e.id = :id AND e.retryCount = 0 "
            + "AND e.status = com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventStatus.PENDING")
    int deleteUnstarted(@Param("id") Long id);

    /** 未着手（PENDING かつ retry_count 0）の行だけに診断を書く。 */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE ShiftBudgetFailedEventEntity e SET e.errorMessage = :error WHERE e.id = :id AND e.retryCount = 0 "
            + "AND e.status = com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventStatus.PENDING")
    int noteUnstartedFailure(@Param("id") Long id, @Param("error") String error);

    /**
     * リトライバッチ用クエリ: {@code statuses} に含まれる行のうち、
     * 最終リトライ時刻が NULL（未着手）または {@code threshold} 以前のものを抽出する。
     *
     * <p>新しいレコードと、リトライから一定時間経過したレコードの両方を拾うために
     * OR で結合している。{@code Pageable} で 1 バッチあたりの処理上限を制御。</p>
     */
    @Query("""
            SELECT e FROM ShiftBudgetFailedEventEntity e
             WHERE e.status IN :statuses
               AND (e.lastRetriedAt IS NULL OR e.lastRetriedAt < :threshold)
             ORDER BY e.id ASC
            """)
    List<ShiftBudgetFailedEventEntity> findRetryablePending(
            @Param("statuses") List<ShiftBudgetFailedEventStatus> statuses,
            @Param("threshold") LocalDateTime threshold,
            Pageable pageable);

    /** 管理 API: 組織配下の全失敗イベントを新しい順に取得。 */
    @Query("""
            SELECT e FROM ShiftBudgetFailedEventEntity e
             WHERE e.organizationId = :orgId
             ORDER BY e.id DESC
            """)
    List<ShiftBudgetFailedEventEntity> findByOrganizationId(
            @Param("orgId") Long organizationId,
            Pageable pageable);

    /** 管理 API: 組織配下を status で絞り込み、新しい順に取得。 */
    @Query("""
            SELECT e FROM ShiftBudgetFailedEventEntity e
             WHERE e.organizationId = :orgId
               AND e.status = :status
             ORDER BY e.id DESC
            """)
    List<ShiftBudgetFailedEventEntity> findByOrganizationIdAndStatus(
            @Param("orgId") Long organizationId,
            @Param("status") ShiftBudgetFailedEventStatus status,
            Pageable pageable);

    /** 公開勤務枠の時給不備を、管理 API での対応状態にかかわらず実行単位で読む。 */
    @Query(value = """
            SELECT f.* FROM shift_budget_failed_events f
             WHERE f.organization_id IN (:organizationIds)
               AND f.event_type = 'CONSUMPTION_RECORD'
               AND f.source_id = :scheduleId
               AND JSON_CONTAINS(f.payload, JSON_OBJECT(
                       'schema_version', :schemaVersion, 'execution_id', :executionId,
                       'shift_schedule_id', :scheduleId, 'publication_generation', :generation))
               AND JSON_UNQUOTE(JSON_EXTRACT(f.payload, '$.reason')) IN ('MISSING', 'NON_POSITIVE')
             ORDER BY f.id
            """, nativeQuery = true)
    List<ShiftBudgetFailedEventEntity> findPublicationRateFailures(
            @Param("executionId") String executionId, @Param("scheduleId") long scheduleId,
            @Param("generation") long generation, @Param("schemaVersion") int schemaVersion,
            @Param("organizationIds") Set<Long> organizationIds);

    /**
     * CMP-260909-2152: 締めの試行の失敗（年度 CLOSED／削除済み・仕訳衝突・件数不一致・例外）が記録された割当×期間キーと種別。列は {@code source_id（割当ID）, period_key, operation, 最後の失敗イベントID}。
     * 日次バッチは仕訳衝突（JOURNAL_CONFLICT。決定4）の割当×期間を自動で締め直さず（手動の再締めで回収する）、それ以外の失敗の
     * 履歴がある割当×期間は再試行の別枠で数える（r20 P2。失敗し続ける古いキーが新規の枠を使い切らないようにする）。
     */
    @Query(value = "SELECT f.source_id, JSON_UNQUOTE(JSON_EXTRACT(f.payload, '$.period_key')), "
            + "JSON_UNQUOTE(JSON_EXTRACT(f.payload, '$.operation')), MAX(f.id) FROM shift_budget_failed_events f "
            + "WHERE f.event_type = 'MONTHLY_CLOSE' AND f.source_id IN (:allocationIds) "
            + "AND JSON_EXTRACT(f.payload, '$.period_key') IS NOT NULL "
            + "AND JSON_UNQUOTE(JSON_EXTRACT(f.payload, '$.operation')) IN "
            + "('POST_FY_CLOSED', 'POST_FY_DELETED', 'JOURNAL_CONFLICT', 'COMMIT_MISMATCH', 'CLOSE_FAILED') "
            + "GROUP BY 1, 2, 3", nativeQuery = true)
    List<Object[]> findMonthlyCloseFailureKeys(@Param("allocationIds") java.util.Collection<Long> allocationIds);
}
