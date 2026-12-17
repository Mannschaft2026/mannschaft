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
     * 締め記録群の訂正行をすべて行ロック付きで読む（重複検査用）。ロック付き読み取りは最新のコミット済み行を読むため、
     * 年度行ロックを待つ間に確定した他の締めの訂正も見える（Codex r2 P1-3）。各明細の最新は呼出側が revision で選ぶ
     * （副問合せはロック付き読み取りでもスナップショットを読むため、{@link #findLatestPerLine} は使わない）。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT c FROM BudgetMonthlyCloseCorrectionEntity c WHERE c.closeRecordId IN :recordIds")
    List<BudgetMonthlyCloseCorrectionEntity> findAllByCloseRecordIdsForUpdate(@Param("recordIds") Collection<UUID> recordIds);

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
