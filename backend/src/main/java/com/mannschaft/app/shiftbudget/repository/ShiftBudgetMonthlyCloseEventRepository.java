package com.mannschaft.app.shiftbudget.repository;

import com.mannschaft.app.shiftbudget.ShiftBudgetCloseEventState;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetMonthlyCloseEventEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 締めイベント（(c)）リポジトリ（CMP-260909-2152 確定設計 r12 §3）。
 */
@Repository
public interface ShiftBudgetMonthlyCloseEventRepository extends JpaRepository<ShiftBudgetMonthlyCloseEventEntity, UUID> {

    /** 割当の、指定の状態・由来の締めイベントの件数（同じ割当に印の無い旧締めが複数あるかの判定。Codex r7 P1）。 */
    long countByAllocationIdAndStateAndOrigin(Long allocationId, ShiftBudgetCloseEventState state,
                                              com.mannschaft.app.shiftbudget.ShiftBudgetCloseEventOrigin origin);

    /** 割当×期間キーの有効イベント（ABORTED 以外）を {@code FOR UPDATE} で取る（Prepare・ensureCloseEvent 用）。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT e FROM ShiftBudgetMonthlyCloseEventEntity e WHERE e.allocationId = :allocationId "
            + "AND e.targetMonth = :targetMonth AND e.state <> com.mannschaft.app.shiftbudget.ShiftBudgetCloseEventState.ABORTED")
    Optional<ShiftBudgetMonthlyCloseEventEntity> findActiveForUpdate(@Param("allocationId") Long allocationId,
                                                                    @Param("targetMonth") String targetMonth);

    /** 割当×期間キーの指定状態のイベント（ロックなし。月次締め後の訂正が CLOSED の締めを引く。CMP-260909-2152 β）。 */
    Optional<ShiftBudgetMonthlyCloseEventEntity> findByAllocationIdAndTargetMonthAndState(Long allocationId, String targetMonth,
                                                                                    ShiftBudgetCloseEventState state);

    /** 割当の指定状態のイベント全件（ロックなし。訂正画面の読み取りが締め期間キーをまとめて引く。CMP-260909-2152）。 */
    List<ShiftBudgetMonthlyCloseEventEntity> findByAllocationIdAndState(Long allocationId,
                                                                        ShiftBudgetCloseEventState state);

    /** イベントを {@code FOR UPDATE} で取る（Commit・Abort 用）。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT e FROM ShiftBudgetMonthlyCloseEventEntity e WHERE e.id = :id")
    Optional<ShiftBudgetMonthlyCloseEventEntity> findByIdForUpdate(@Param("id") UUID id);

    /** 割当の指定状態のイベントを共有ロック付きで読む（割当の変更・削除の可否判定。通常 SELECT の古いスナップショットで見落とさない）。 */
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("SELECT e FROM ShiftBudgetMonthlyCloseEventEntity e WHERE e.allocationId = :allocationId AND e.state IN :states")
    List<ShiftBudgetMonthlyCloseEventEntity> lockByAllocationAndStates(@Param("allocationId") Long allocationId,
                                                                      @Param("states") Collection<ShiftBudgetCloseEventState> states);

    /** イベントの割当 ID（スカラー射影。ロック前の発見用で、管理下エンティティを作らない）。 */
    @Query("SELECT e.allocationId FROM ShiftBudgetMonthlyCloseEventEntity e WHERE e.id = :id")
    Optional<Long> findAllocationIdById(@Param("id") UUID id);

    /** 状態の通常 SELECT（ロックしない参照。割当削除の可否など）。 */
    boolean existsByAllocationIdAndStateIn(Long allocationId, Collection<ShiftBudgetCloseEventState> states);

    /** 指定日を含む期間の、指定状態のイベント（締め済み・PREPARED 判定の current read 用に共有ロックで読む）。 */
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("SELECT e FROM ShiftBudgetMonthlyCloseEventEntity e, ShiftBudgetClosePeriodEntity p "
            + "WHERE p.id = e.closePeriodId AND e.allocationId = :allocationId AND e.state IN :states "
            + "AND p.periodStart <= :date AND p.periodEnd >= :date")
    List<ShiftBudgetMonthlyCloseEventEntity> findCoveringDateShared(@Param("allocationId") Long allocationId,
                                                                    @Param("date") LocalDate date,
                                                                    @Param("states") Collection<ShiftBudgetCloseEventState> states);

    /**
     * 割当の CLOSED イベントの期間（開始・終了日）を一括で取る（ロックなし。Prepare の勤務枠日付追従で、移動先が締め済み期間かを
     * メモリ上で判定する。消化行ごとに照会しない。CMP-260909-2152 r16 P3-5）。
     */
    @Query("SELECT p.periodStart AS periodStart, p.periodEnd AS periodEnd "
            + "FROM ShiftBudgetMonthlyCloseEventEntity e, ShiftBudgetClosePeriodEntity p "
            + "WHERE p.id = e.closePeriodId AND e.allocationId = :allocationId "
            + "AND e.state = com.mannschaft.app.shiftbudget.ShiftBudgetCloseEventState.CLOSED")
    List<PeriodRange> findClosedPeriodRanges(@Param("allocationId") Long allocationId);

    /** 割当群の有効イベント（ABORTED 以外）の期間キーと状態（バッチ・追いつきの「締め済み判定」を1クエリで行う）。 */
    @Query("SELECT e.allocationId AS allocationId, e.targetMonth AS targetMonth, e.state AS state "
            + "FROM ShiftBudgetMonthlyCloseEventEntity e WHERE e.allocationId IN :allocationIds "
            + "AND e.state <> com.mannschaft.app.shiftbudget.ShiftBudgetCloseEventState.ABORTED")
    List<EventKeyRow> findActiveKeys(@Param("allocationIds") Collection<Long> allocationIds);

    /**
     * 日次バッチの候補割当（CMP-260909-2152 確定設計 r12 §7）。生存かつ開始が昨日以前で、次のいずれかに当たる割当。組織ID・割当ID昇順。
     * 1クエリで抽出する。
     * <ul>
     *   <li>期間終了を覆う CLOSED イベントが無い</li>
     *   <li>期間開始を覆う CLOSED イベントが無い、または CLOSED の期間の直後（終了日の翌日に始まる期間）が CLOSED でないまま
     *       割当終了日より前で途切れている（未締めの期間が残る）。旧締めの取り込み（LEGACY_IMPORT）は先頭から連続している保証が無く、
     *       終了日の期間だけが CLOSED のことがある（CMP-260909-2152 r16 P2-2）。期間行は組織内で連続する（次の期間は前の期間の翌日に始まる）。
     *       直後の期間は期間キー＋1か月のキーで (allocation_id, active_month) 一意索引から1件だけ引き、日付の連続性も確かめる
     *       （期間テーブルとの結合後の日付比較では索引で後続1件に絞れず、締め済みの長期割当の履歴を毎日反復走査する。CMP-260909-2152 r17 P2）</li>
     *   <li>PREPARED がある（再開対象）</li>
     * </ul>
     */
    @Query(value = "SELECT a.id FROM shift_budget_allocations a "
            + "WHERE a.deleted_at IS NULL AND a.period_start <= :yesterday "
            + "AND (NOT EXISTS (SELECT 1 FROM shift_budget_monthly_close_events e "
            + "                 JOIN shift_budget_close_periods p ON p.id = e.close_period_id "
            + "                 WHERE e.allocation_id = a.id AND e.state = 'CLOSED' AND p.period_end >= a.period_end) "
            + "     OR NOT EXISTS (SELECT 1 FROM shift_budget_monthly_close_events e3 "
            + "                    JOIN shift_budget_close_periods p3 ON p3.id = e3.close_period_id "
            + "                    WHERE e3.allocation_id = a.id AND e3.state = 'CLOSED' "
            + "                      AND p3.period_start <= a.period_start AND p3.period_end >= a.period_start) "
            + "     OR EXISTS (SELECT 1 FROM shift_budget_monthly_close_events e4 "
            + "                JOIN shift_budget_close_periods p4 ON p4.id = e4.close_period_id "
            + "                WHERE e4.allocation_id = a.id AND e4.state = 'CLOSED' "
            + "                  AND p4.period_end >= a.period_start AND p4.period_end < a.period_end "
            + "                  AND NOT EXISTS (SELECT 1 FROM shift_budget_monthly_close_events e5 "
            + "                                  JOIN shift_budget_close_periods p5 ON p5.id = e5.close_period_id "
            + "                                  WHERE e5.allocation_id = a.id "
            + "                                    AND e5.active_month = DATE_FORMAT(DATE_ADD(STR_TO_DATE(CONCAT(e4.target_month, '-01'), "
            + "                                        '%Y-%m-%d'), INTERVAL 1 MONTH), '%Y-%m') "
            + "                                    AND e5.state = 'CLOSED' "
            + "                                    AND p5.period_start = DATE_ADD(p4.period_end, INTERVAL 1 DAY))) "
            + "     OR EXISTS (SELECT 1 FROM shift_budget_monthly_close_events e2 "
            + "                WHERE e2.allocation_id = a.id AND e2.state = 'PREPARED')) "
            + "ORDER BY a.organization_id, a.id", nativeQuery = true)
    List<Long> findDailyCandidateAllocationIds(@Param("yesterday") LocalDate yesterday);

    /** 期間の射影（開始・終了日）。 */
    interface PeriodRange {
        LocalDate getPeriodStart();

        LocalDate getPeriodEnd();
    }

    /** 有効イベントの射影（allocationId・期間キー・状態）。 */
    interface EventKeyRow {
        Long getAllocationId();

        String getTargetMonth();

        ShiftBudgetCloseEventState getState();
    }
}
