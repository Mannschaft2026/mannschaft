package com.mannschaft.app.budget.repository;

import com.mannschaft.app.budget.entity.BudgetMonthlyCloseRecordEntity;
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
 * CMP-260909-2152 月次締め記録 (a) のリポジトリ。
 */
public interface BudgetMonthlyCloseRecordRepository extends JpaRepository<BudgetMonthlyCloseRecordEntity, UUID> {

    Optional<BudgetMonthlyCloseRecordEntity> findByOriginalTransactionId(Long originalTransactionId);

    /** 訂正 TX が締め記録を直列化するための行ロック付き取得。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM BudgetMonthlyCloseRecordEntity r WHERE r.originalTransactionId = :transactionId")
    Optional<BudgetMonthlyCloseRecordEntity> findByOriginalTransactionIdForUpdate(
            @Param("transactionId") Long transactionId);

    List<BudgetMonthlyCloseRecordEntity> findByAllocationId(Long allocationId);

    /**
     * 割当ごとの訂正差額合計。割当数に依らず1クエリ。
     * 戻り値は [allocationId, 仕訳ベースの差額合計（丸め済みの月合計の増減）, 丸め前の差額合計] の組。
     */
    @Query("SELECT r.allocationId, SUM(r.postedTotal - r.originalAmount), SUM(r.exactTotal - r.originalExactTotal) "
            + "FROM BudgetMonthlyCloseRecordEntity r "
            + "WHERE r.allocationId IN :allocationIds GROUP BY r.allocationId")
    List<Object[]> sumCorrectionDeltaByAllocationIds(@Param("allocationIds") Collection<Long> allocationIds);

    /**
     * 割当ごとの締め記録の訂正番号の合計（訂正の版）。割当数に依らず1クエリ。訂正が1件確定するたびに必ず増えるため、
     * 訂正の値と shiftbudget の基準額を読んだ前後でこれを照合し、同じ時点で整合した値かを確かめる（CMP-260909-2152 Codex r8 P1／r9 P2）。
     * 戻り値は [allocationId, 訂正番号の合計] の組（締め記録の無い割当は含まない）。
     */
    @Query("SELECT r.allocationId, SUM(r.revision) FROM BudgetMonthlyCloseRecordEntity r "
            + "WHERE r.allocationId IN :allocationIds GROUP BY r.allocationId")
    List<Object[]> sumRevisionByAllocationIds(@Param("allocationIds") Collection<Long> allocationIds);
}
