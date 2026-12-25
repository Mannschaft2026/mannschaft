package com.mannschaft.app.safetycheck.repository;

import com.mannschaft.app.safetycheck.SafetyCheckScopeType;
import com.mannschaft.app.safetycheck.SafetyCheckStatus;
import com.mannschaft.app.safetycheck.entity.SafetyCheckEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/**
 * 安否確認リポジトリ。
 */
public interface SafetyCheckRepository extends JpaRepository<SafetyCheckEntity, Long> {

    /**
     * 状態を変える操作（終了・リマインド）用に、行を排他ロックして取得する。
     *
     * <p>更新は全列の UPDATE なので、無ロックで読んだ古い状態を保存すると、同時に確定した終了を取り消してしまう。
     * 状態の検査は必ず本メソッドで取得した後に行う。ロックは安否確認の行 → 回答の行の順に取る。</p>
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT sc FROM SafetyCheckEntity sc WHERE sc.id = :id")
    Optional<SafetyCheckEntity> findByIdForUpdate(@Param("id") Long id);

    /**
     * 回答の登録用に、行を共有ロックして取得する。多数の同時回答は互いに待たず、終了とだけ排他になる。
     *
     * <p>共有から排他への昇格はデッドロックになるため、本メソッドで取得した行を更新しないこと。</p>
     */
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("SELECT sc FROM SafetyCheckEntity sc WHERE sc.id = :id")
    Optional<SafetyCheckEntity> findByIdForShare(@Param("id") Long id);

    /**
     * スコープ別の安否確認一覧を作成日時降順で取得する。
     */
    Page<SafetyCheckEntity> findByScopeTypeAndScopeIdOrderByCreatedAtDesc(
            SafetyCheckScopeType scopeType, Long scopeId, Pageable pageable);

    /**
     * スコープ別かつステータス指定で安否確認一覧を取得する。
     */
    Page<SafetyCheckEntity> findByScopeTypeAndScopeIdAndStatusOrderByCreatedAtDesc(
            SafetyCheckScopeType scopeType, Long scopeId, SafetyCheckStatus status, Pageable pageable);

    /**
     * アクティブな安否確認一覧を取得する（リマインド処理用）。
     */
    List<SafetyCheckEntity> findByStatus(SafetyCheckStatus status);

    /**
     * スコープ別の安否確認履歴を取得する（クローズ済み）。
     */
    @Query("SELECT sc FROM SafetyCheckEntity sc WHERE sc.scopeType = :scopeType AND sc.scopeId = :scopeId "
            + "AND sc.status = 'CLOSED' ORDER BY sc.closedAt DESC")
    Page<SafetyCheckEntity> findClosedByScopeOrderByClosedAtDesc(
            @Param("scopeType") SafetyCheckScopeType scopeType,
            @Param("scopeId") Long scopeId,
            Pageable pageable);
}
