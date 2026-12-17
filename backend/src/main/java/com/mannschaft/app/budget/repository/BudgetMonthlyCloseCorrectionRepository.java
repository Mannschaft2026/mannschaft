package com.mannschaft.app.budget.repository;

import com.mannschaft.app.budget.entity.BudgetMonthlyCloseCorrectionEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * CMP-260909-2152 月次締め後の訂正履歴 (b) のリポジトリ。書込みは INSERT のみ（UPDATE / DELETE を呼ばない）。
 */
public interface BudgetMonthlyCloseCorrectionRepository
        extends JpaRepository<BudgetMonthlyCloseCorrectionEntity, UUID> {

    Optional<BudgetMonthlyCloseCorrectionEntity> findByCommandId(UUID commandId);

    /**
     * 同じ command の保存済み結果を、ロック付き読み取りで探す。ロック付き読み取りは REPEATABLE READ の
     * スナップショットではなく最新のコミット済み行を読むため、行ロック待ちの間に先行リクエストが確定した
     * 同 command の結果を取りこぼさない。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT c FROM BudgetMonthlyCloseCorrectionEntity c WHERE c.commandId = :commandId")
    Optional<BudgetMonthlyCloseCorrectionEntity> findByCommandIdForUpdate(@Param("commandId") UUID commandId);

    Optional<BudgetMonthlyCloseCorrectionEntity> findByIdAndCloseRecordId(UUID id, UUID closeRecordId);

    Optional<BudgetMonthlyCloseCorrectionEntity> findFirstByCloseRecordIdAndConsumptionIdOrderByRevisionDesc(
            UUID closeRecordId, Long consumptionId);

    Optional<BudgetMonthlyCloseCorrectionEntity> findFirstByCloseRecordIdAndAddedLineIdOrderByRevisionDesc(
            UUID closeRecordId, UUID addedLineId);

    /**
     * 指定の勤務枠の追加明細（ADD）の訂正行を、割当・締め期間を問わずすべて行ロック付きで読む（重複検査用。Codex r3 P1-B）。
     * ロック付き読み取りは最新のコミット済み行を読むため、勤務枠の行ロックを待つ間に確定した追加・復活も見える。
     * 各明細の最新は呼出側が revision で選ぶ（副問合せはロック付き読み取りでもスナップショットを読むため使わない）。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT c FROM BudgetMonthlyCloseCorrectionEntity c WHERE c.lineKind = 'ADDED' AND c.slotId = :slotId")
    List<BudgetMonthlyCloseCorrectionEntity> findAddedBySlotIdForUpdate(@Param("slotId") Long slotId);

    /**
     * 指定の勤務枠群の追加明細（ADD）の訂正行を、割当・締め期間を問わずすべて共有ロック付きで読む（公開・再公開の予定記録の
     * 検査用。Codex r3 P1-C）。呼出側（shiftbudget の記録 TX）は勤務枠の行ロックを取った後に読むので、取消の取消・追加の
     * 確定と直列化され、最新のコミット済み行を読む。各明細の最新は呼出側が revision で選ぶ。
     */
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("SELECT c FROM BudgetMonthlyCloseCorrectionEntity c WHERE c.lineKind = 'ADDED' AND c.slotId IN :slotIds")
    List<BudgetMonthlyCloseCorrectionEntity> findAddedBySlotIdsForShare(@Param("slotIds") Collection<Long> slotIds);

    /**
     * 指定の元の確定明細（消化行ID）の訂正行を、締め記録を問わずすべて行ロック付きで読む（重複検査用。各明細の最新は呼出側が選ぶ）。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT c FROM BudgetMonthlyCloseCorrectionEntity c WHERE c.consumptionId IN :consumptionIds")
    List<BudgetMonthlyCloseCorrectionEntity> findAllByConsumptionIdsForUpdate(
            @Param("consumptionIds") Collection<Long> consumptionIds);

    /**
     * 勤務枠×人の計上を排他する直列化点（Codex r3 P1-C）: 勤務枠（shift_slots）の行を FOR UPDATE で取る。
     *
     * <p>越境の理由: 締め後追加・取消の取消（budget の訂正 TX）と、公開・再公開の予定記録（shiftbudget の記録 TX）は
     * 別ドメインの TX で同じ「勤務枠×人」を計上する。両者が共有できる既存の行は勤務枠の行だけなので、両 TX が
     * 自分の検査より前にこの行を取り、後から入った側が先の計上を最新のコミット済みで読む（新しい表は作らない）。
     * 他ドメインの表への書込みはせず、行ロックを取るだけ。削除済みの枠でも行があれば取る（空なら直列化は不要）。</p>
     */
    @Query(value = "SELECT id FROM shift_slots WHERE id = :slotId FOR UPDATE", nativeQuery = true)
    List<Long> lockShiftSlot(@Param("slotId") Long slotId);

    /**
     * 勤務枠×人の生存消化（予定 PLANNED・確定 CONFIRMED。割当を問わない）を共有ロック付きで読む（重複検査用。
     * Codex r3 P1-B・P1-C）。列は {@code id, status}。{@link #lockShiftSlot} の後に呼ぶので、公開側の予定記録と
     * 直列化され、最新のコミット済み行を読む（越境の理由は {@link #lockShiftSlot} と同じ。読むだけで書かない）。
     */
    @Query(value = "SELECT c.id, c.status FROM shift_budget_consumptions c WHERE c.slot_id = :slotId "
            + "AND c.user_id = :userId AND c.deleted_at IS NULL AND c.status IN ('PLANNED', 'CONFIRMED') FOR SHARE",
            nativeQuery = true)
    List<Object[]> findLiveConsumptionsOfSlotUserForShare(@Param("slotId") Long slotId, @Param("userId") Long userId);

    /**
     * 指定の勤務枠の追加明細（ADD）ごとの最新の訂正行（Codex r2 P1-2: 締め後に追加済みの枠×人を、公開・再公開の記録で
     * 予定（PLANNED）として二重に計上しないため）。勤務枠数・訂正件数に依らず1クエリ。
     */
    @Query("SELECT c FROM BudgetMonthlyCloseCorrectionEntity c WHERE c.lineKind = 'ADDED' AND c.slotId IN :slotIds "
            + "AND c.revision = (SELECT MAX(c2.revision) FROM BudgetMonthlyCloseCorrectionEntity c2 "
            + "WHERE c2.closeRecordId = c.closeRecordId AND c2.addedLineId = c.addedLineId)")
    List<BudgetMonthlyCloseCorrectionEntity> findLatestAddedBySlotIds(@Param("slotIds") Collection<Long> slotIds);

    /** 履歴の1ページ（revision 昇順）。 */
    Page<BudgetMonthlyCloseCorrectionEntity> findByCloseRecordIdOrderByRevisionAscIdAsc(UUID closeRecordId, Pageable pageable);

    /**
     * 各明細の最新の訂正行だけを返す（元の確定明細は消化行ID、追加明細は追加明細ID が同じ行を1明細とみなす）。
     * 訂正が何件あっても明細数にしか依存しない。
     */
    @Query("SELECT c FROM BudgetMonthlyCloseCorrectionEntity c WHERE c.closeRecordId IN :recordIds "
            + "AND c.revision = (SELECT MAX(c2.revision) FROM BudgetMonthlyCloseCorrectionEntity c2 "
            + "WHERE c2.closeRecordId = c.closeRecordId "
            + "AND ((c.consumptionId IS NOT NULL AND c2.consumptionId = c.consumptionId) "
            + "OR (c.addedLineId IS NOT NULL AND c2.addedLineId = c.addedLineId)))")
    List<BudgetMonthlyCloseCorrectionEntity> findLatestPerLine(@Param("recordIds") Collection<UUID> recordIds);
}
