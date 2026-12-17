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
     * 割当の全締め記録を行ロック付きで読む（ID 昇順）。ロック付き読み取りは REPEATABLE READ のスナップショットではなく
     * 最新のコミット済み行を読むため、年度行ロックを待つ間に別の締め期間で確定した締め記録を取りこぼさない
     * （Codex r2 P1-3: 締め期間をまたぐ重複検査）。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM BudgetMonthlyCloseRecordEntity r WHERE r.allocationId = :allocationId ORDER BY r.id")
    List<BudgetMonthlyCloseRecordEntity> findByAllocationIdForUpdate(@Param("allocationId") Long allocationId);

    /**
     * 割当ごとの訂正差額合計。割当数に依らず1クエリ。
     * 戻り値は [allocationId, 仕訳ベースの差額合計（丸め済みの月合計の増減）, 丸め前の差額合計] の組。
     */
    @Query("SELECT r.allocationId, SUM(r.postedTotal - r.originalAmount), SUM(r.exactTotal - r.originalExactTotal) "
            + "FROM BudgetMonthlyCloseRecordEntity r "
            + "WHERE r.allocationId IN :allocationIds GROUP BY r.allocationId")
    List<Object[]> sumCorrectionDeltaByAllocationIds(@Param("allocationIds") Collection<Long> allocationIds);
}
