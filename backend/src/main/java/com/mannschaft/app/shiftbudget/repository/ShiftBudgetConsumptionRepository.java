package com.mannschaft.app.shiftbudget.repository;

import com.mannschaft.app.shiftbudget.ShiftBudgetCancelReason;
import com.mannschaft.app.shiftbudget.ShiftBudgetConsumptionStatus;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetConsumptionEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * F08.7 シフト予算消化記録リポジトリ。
 *
 * <p>設計書 F08.7 (v1.2) §5.3 / §11 / §11.1 に準拠。</p>
 */
@Repository
public interface ShiftBudgetConsumptionRepository
        extends JpaRepository<ShiftBudgetConsumptionEntity, Long> {

    /**
     * 同一 (slot_id, user_id, status) の生存レコードを検索する。
     *
     * <p>設計書 §11.1 の (1) 同一 (slot, user) 再 INSERT パターンで利用。
     * 既存 PLANNED を CANCELLED に遷移させる前段の検索に相当。</p>
     */
    Optional<ShiftBudgetConsumptionEntity> findBySlotIdAndUserIdAndStatusAndDeletedAtIsNull(
            Long slotId, Long userId, ShiftBudgetConsumptionStatus status);

    /**
     * 指定 allocation 配下で指定ステータス群に該当する生存レコードを取得する。
     */
    List<ShiftBudgetConsumptionEntity> findByAllocationIdAndStatusInAndDeletedAtIsNull(
            Long allocationId, Collection<ShiftBudgetConsumptionStatus> statuses);

    /**
     * 指定 allocation 配下で指定ステータス群に該当する生存レコードが存在するかを判定する。
     *
     * <p>設計書 §5.2 HAS_CONSUMPTIONS 制約チェックに対応。
     * {@link ShiftBudgetConsumptionStatus#PLANNED}/{@link ShiftBudgetConsumptionStatus#CONFIRMED}
     * が残っていれば allocation の論理削除を 409 で拒否する判定に使う。</p>
     */
    boolean existsByAllocationIdAndStatusInAndDeletedAtIsNull(
            Long allocationId, Collection<ShiftBudgetConsumptionStatus> statuses);

    /**
     * CMP-260910-1558: 割当ごとの「確定済み」を、生存 CONFIRMED 消化の件数と金額合計として集計する。
     *
     * <p>割当の確定額表示（一覧・詳細・消化サマリ）、割当削除の可否判定、確定済み消化の解除可否は、
     * すべてこの集計を唯一の定義として使う。集計列 {@code allocation.confirmed_amount} は
     * 同じ値の写し（キャッシュ）に過ぎず、CMP-260910-1556 の部分適用のように写しだけがずれると
     * 「確定額 0 円なのに確定済みだから消せない」という矛盾を生んだため、判定にも表示にも使わない。</p>
     *
     * <p>CONFIRMED が 1 件も無い割当は結果に現れない（呼び出し側で 0 件・0 円として扱う）。</p>
     */
    @Query("SELECT c.allocationId AS allocationId, COUNT(c) AS confirmedCount, "
            + "SUM(c.amount) AS confirmedAmount "
            + "FROM ShiftBudgetConsumptionEntity c "
            + "WHERE c.allocationId IN :allocationIds "
            + "AND c.status = com.mannschaft.app.shiftbudget.ShiftBudgetConsumptionStatus.CONFIRMED "
            + "AND c.deletedAt IS NULL "
            + "GROUP BY c.allocationId")
    List<ConfirmedAggregateRow> aggregateLiveConfirmed(@Param("allocationIds") Collection<Long> allocationIds);

    /** CMP-260910-1558: 割当の生存 CONFIRMED 消化を ID 順で返す（確定済み消化の一覧・解除用）。 */
    List<ShiftBudgetConsumptionEntity> findByAllocationIdAndStatusAndDeletedAtIsNullOrderByIdAsc(
            Long allocationId, ShiftBudgetConsumptionStatus status);

    /**
     * CMP-260910-1558: 指定 ID の生存 CONFIRMED 消化を取消（{@link ShiftBudgetCancelReason#MANUAL_REVERSE}）へ遷移させ、
     * 実際に更新できた件数を返す。会計未計上の確定済み消化を管理者が解除するときだけ使う。
     * 一括更新はライフサイクルコールバックを通らないため updatedAt も更新し、旧 managed entity は clear する。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE ShiftBudgetConsumptionEntity c "
            + "SET c.status = com.mannschaft.app.shiftbudget.ShiftBudgetConsumptionStatus.CANCELLED, "
            + "c.cancelReason = com.mannschaft.app.shiftbudget.ShiftBudgetCancelReason.MANUAL_REVERSE, "
            + "c.cancelledAt = :cancelledAt, c.updatedAt = :cancelledAt "
            + "WHERE c.id IN :ids "
            + "AND c.status = com.mannschaft.app.shiftbudget.ShiftBudgetConsumptionStatus.CONFIRMED "
            + "AND c.deletedAt IS NULL")
    int releaseConfirmedByIds(@Param("ids") Collection<Long> ids, @Param("cancelledAt") LocalDateTime cancelledAt);

    /**
     * 指定シフトに紐付く生存消化レコードを全件取得する（シフトキャンセル hook 用）。
     */
    List<ShiftBudgetConsumptionEntity> findByShiftIdAndDeletedAtIsNull(Long shiftId);

    /** 同一シフトを複数経路が取り消す際も、消化PKを同じ順でclaimする。 */
    List<ShiftBudgetConsumptionEntity> findByShiftIdAndDeletedAtIsNullOrderByIdAsc(Long shiftId);

    /**
     * 生存PLANNEDを取消へclaimし、実際に更新できた件数を返す。
     * 一括更新はライフサイクルコールバックを通らないためupdatedAtも更新し、旧managed entityはclearする。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE ShiftBudgetConsumptionEntity c "
            + "SET c.status = com.mannschaft.app.shiftbudget.ShiftBudgetConsumptionStatus.CANCELLED, "
            + "c.cancelReason = :reason, c.cancelledAt = :cancelledAt, c.updatedAt = :cancelledAt "
            + "WHERE c.id = :id "
            + "AND c.status = com.mannschaft.app.shiftbudget.ShiftBudgetConsumptionStatus.PLANNED "
            + "AND c.deletedAt IS NULL")
    int cancelPlannedById(@Param("id") Long id, @Param("reason") ShiftBudgetCancelReason reason,
                          @Param("cancelledAt") LocalDateTime cancelledAt);

    /**
     * CMP-260909-1445: 孤児 PLANNED 消化を抱えるシフトを列挙する（整合バッチ用）。
     *
     * <p>「シフトが ARCHIVED もしくは論理削除済みなのに PLANNED 消化が残っている」行が孤児である。
     * 原因系（イベント未発行・リスナー失敗・将来の新経路での書き漏れ）に依らず、状態だけを見て
     * 収束させるための検出クエリ。</p>
     *
     * <p><b>ドメイン越境について</b>: shiftbudget から shift ドメインの {@code shift_schedules} を
     * 直接 JOIN している。同一リポジトリ群の {@code ShiftBudgetRateQueryRepository} が
     * {@code teams} / {@code memberships} を同様に読んでいる前例に倣う。整合検出は
     * 「両ドメインの状態のズレ」そのものを見る処理であり、片側だけを見る実装では表現できない。
     * 参照は read-only で、書き込みは自ドメインの {@code cancelAllForShift} に閉じている。</p>
     *
     * @param limit 1 回の実行で返すシフト件数の上限
     */
    @Query(value =
            "SELECT s.id AS shiftId, s.team_id AS teamId, s.publication_generation AS publicationGeneration "
                    + "FROM shift_budget_consumptions c "
                    + "INNER JOIN shift_schedules s ON s.id = c.shift_id "
                    + "WHERE c.status = 'PLANNED' AND c.deleted_at IS NULL "
                    + "  AND (s.status = 'ARCHIVED' OR s.deleted_at IS NOT NULL) "
                    + "GROUP BY s.id, s.team_id, s.publication_generation "
                    + "ORDER BY s.id "
                    + "LIMIT :limit",
            nativeQuery = true)
    List<OrphanConsumptionShiftRow> findShiftsWithOrphanPlannedConsumptions(@Param("limit") int limit);

    /**
     * 指定シフトの、取消の対象になる PLANNED 消化を、計上先の割当・組織ごとに集計して返す。
     *
     * <p>F01.2.1 AC-G125: 取消（#15）・照合バッチ（#16）は、チームの親組織を再解決せず、
     * 計上時に消化行が紐づけた割当（{@code allocation_id}）の組織を使う。消化行には organization_id の
     * 列が無いため、割当を引いて得る（DDL は変えない）。取消の対象は {@code cancelAllForShift} と同じ
     * PLANNED のみで、CANCELLED / CONFIRMED の古い行は含めない（今回の取消と無関係な組織を拾わない）。
     * 取消<b>より前</b>に呼ぶこと（取消後は PLANNED でなくなり空になる）。</p>
     */
    @Query(value =
            "SELECT a.id AS allocationId, a.organization_id AS organizationId, COUNT(*) AS plannedCount "
                    + "FROM shift_budget_consumptions c "
                    + "INNER JOIN shift_budget_allocations a ON a.id = c.allocation_id "
                    + "WHERE c.shift_id = :shiftId AND c.status = 'PLANNED' AND c.deleted_at IS NULL "
                    + "GROUP BY a.id, a.organization_id "
                    + "ORDER BY a.id",
            nativeQuery = true)
    List<PlannedAllocationRow> findPlannedAllocationRowsByShiftId(@Param("shiftId") Long shiftId);

    /** 世代上限以下の取消候補を、全経路共通の割当ID・消化ID順で一括取得する。 */
    @Query(value = "SELECT c.id AS consumptionId, c.allocation_id AS allocationId, "
            + "a.organization_id AS organizationId, c.amount AS amount "
            + "FROM shift_budget_consumptions c "
            + "INNER JOIN shift_budget_allocations a ON a.id = c.allocation_id "
            + "WHERE c.shift_id = :shiftId AND c.status = 'PLANNED' AND c.deleted_at IS NULL "
            + "AND c.publication_generation <= :generationUpperBound "
            + "ORDER BY c.allocation_id, c.id", nativeQuery = true)
    List<PlannedCancellationRow> findPlannedCancellationRows(
            @Param("shiftId") Long shiftId, @Param("generationUpperBound") long generationUpperBound);

    /**
     * 指定の枠・ユーザーの PLANNED 消化を、計上先の割当・組織つきで取得する（割当解除による取消用。CMP-261125-2115）。
     * 取消<b>より前</b>に呼ぶこと（取消後は PLANNED でなくなり空になる）。
     */
    @Query(value = "SELECT c.id AS consumptionId, c.allocation_id AS allocationId, "
            + "a.organization_id AS organizationId, c.amount AS amount "
            + "FROM shift_budget_consumptions c "
            + "INNER JOIN shift_budget_allocations a ON a.id = c.allocation_id "
            + "WHERE c.slot_id = :slotId AND c.user_id = :userId AND c.status = 'PLANNED' "
            + "AND c.deleted_at IS NULL "
            + "ORDER BY c.allocation_id, c.id", nativeQuery = true)
    List<PlannedCancellationRow> findPlannedCancellationRowsBySlotAndUser(
            @Param("slotId") Long slotId, @Param("userId") Long userId);

    /**
     * CMP-261125-2115 検分差し戻し（重大 1）: 割当 JSON にいない人に残った PLANNED 消化の (slot, user) を列挙する（整合バッチ用）。
     *
     * <p>実行時の割当解除の後始末（{@code ShiftAssignmentRemovedListener}・{@code @Async} + {@code AFTER_COMMIT}）が
     * 失敗した場合、または {@code event-pool} が溢れてイベント自体が捨てられた場合の取りこぼしを、原因系に依らず
     * 状態だけを見て拾う（{@link #findShiftsWithOrphanPlannedConsumptions} と同じ考え方）。</p>
     *
     * <ul>
     *   <li>対象は<b>生存している枠</b>（{@code deleted_at IS NULL}）と、<b>生存していて ARCHIVED でない</b>シフト表だけ。
     *       ARCHIVED・論理削除済みのシフト表は {@link #findShiftsWithOrphanPlannedConsumptions} が扱う</li>
     *   <li>PLANNED だけ（CONFIRMED は月次締め済みで触らない。PLANNED が残るのは締め前の月だけ）</li>
     *   <li>計上先の組織が F08.7 を明示的に OFF にしているものは除く（取消部品のフラグ判定と同じ。除かないと、
     *       取り消されない行が上限を埋め続けて他の行が永久に拾われない）</li>
     *   <li>割当 JSON の要素は数値・文字列のどちらでも「いる」と判定する（安全側。いる人の消化は消さない）</li>
     * </ul>
     *
     * <p><b>ドメイン越境について</b>: {@link #findShiftsWithOrphanPlannedConsumptions} と同じく、整合検出は両ドメインの
     * 状態のズレそのものを見る処理なので shift ドメインの表を read-only で JOIN する。書き込みは自ドメインの
     * {@code ShiftBudgetConsumptionService} に閉じている。</p>
     *
     * @param limit 1 回の実行で返す組の上限（残りは次回実行が拾う。冪等）
     */
    @Query(value =
            "SELECT c.shift_id AS shiftId, s.team_id AS teamId, c.slot_id AS slotId, c.user_id AS userId "
                    + "FROM shift_budget_consumptions c "
                    + "INNER JOIN shift_slots sl ON sl.id = c.slot_id AND sl.deleted_at IS NULL "
                    + "INNER JOIN shift_schedules s ON s.id = sl.schedule_id "
                    + "  AND s.deleted_at IS NULL AND s.status <> 'ARCHIVED' "
                    + "INNER JOIN shift_budget_allocations a ON a.id = c.allocation_id "
                    + "WHERE c.status = 'PLANNED' AND c.deleted_at IS NULL "
                    + "  AND NOT EXISTS (SELECT 1 FROM budget_configs bc "
                    + "      WHERE bc.scope_type = 'ORGANIZATION' AND bc.scope_id = a.organization_id "
                    + "        AND bc.shift_budget_enabled = FALSE) "
                    + "  AND COALESCE(JSON_CONTAINS(sl.assigned_user_ids, CAST(c.user_id AS JSON)), 0) = 0 "
                    + "  AND COALESCE(JSON_CONTAINS(sl.assigned_user_ids, JSON_QUOTE(CAST(c.user_id AS CHAR))), 0) = 0 "
                    + "GROUP BY c.shift_id, s.team_id, c.slot_id, c.user_id "
                    + "ORDER BY c.slot_id, c.user_id "
                    + "LIMIT :limit",
            nativeQuery = true)
    List<UnassignedPlannedRow> findUnassignedPlannedConsumptions(@Param("limit") int limit);

    /**
     * 枠の行を共有ロック（{@code FOR SHARE}）して、指定ユーザーが割当 JSON にいるかを返す（整合バッチの取消直前の確認用）。
     *
     * <p>戻り値は 0 件（枠が無い）または 1 件で、{@code 1} = いる、または枠が論理削除済み（どちらも取り消さない）、
     * {@code 0} = いない。{@link #findUnassignedPlannedConsumptions} と同じく、数値・文字列のどちらの要素でも「いる」と判定する。
     * ロック読み取りは REPEATABLE READ のスナップショットではなく最新のコミットを読む。</p>
     */
    @Query(value = "SELECT CASE WHEN sl.deleted_at IS NOT NULL "
            + "  OR COALESCE(JSON_CONTAINS(sl.assigned_user_ids, CAST(:userId AS JSON)), 0) = 1 "
            + "  OR COALESCE(JSON_CONTAINS(sl.assigned_user_ids, JSON_QUOTE(CAST(:userId AS CHAR))), 0) = 1 "
            + "THEN 1 ELSE 0 END AS assigned "
            + "FROM shift_slots sl WHERE sl.id = :slotId FOR SHARE",
            nativeQuery = true)
    List<Long> lockSlotAssignmentOfUser(@Param("slotId") Long slotId, @Param("userId") Long userId);

    /** {@link #findUnassignedPlannedConsumptions(int)} の射影。 */
    interface UnassignedPlannedRow {
        Long getShiftId();

        Long getTeamId();

        Long getSlotId();

        Long getUserId();
    }

    /** {@link #aggregateLiveConfirmed(Collection)} の射影。 */
    interface ConfirmedAggregateRow {
        Long getAllocationId();

        Long getConfirmedCount();

        BigDecimal getConfirmedAmount();
    }

    /** claim前の不変スナップショット。clearAutomaticallyで失効するEntityを持ち回らない。 */
    interface PlannedCancellationRow {
        Long getConsumptionId();

        Long getAllocationId();

        Long getOrganizationId();

        BigDecimal getAmount();
    }

    /** {@link #findPlannedAllocationRowsByShiftId(Long)} の射影。 */
    interface PlannedAllocationRow {
        Long getAllocationId();

        Long getOrganizationId();

        Long getPlannedCount();
    }

    /** {@link #findShiftsWithOrphanPlannedConsumptions(int)} の射影。 */
    interface OrphanConsumptionShiftRow {
        Long getShiftId();

        Long getTeamId();

        Long getPublicationGeneration();
    }
}
