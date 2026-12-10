package com.mannschaft.app.budget.repository;

import com.mannschaft.app.budget.entity.BudgetConfigEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.util.Optional;

/**
 * 予算設定リポジトリ。
 */
public interface BudgetConfigRepository extends JpaRepository<BudgetConfigEntity, Long> {

    /**
     * スコープで設定を検索する。
     */
    Optional<BudgetConfigEntity> findByScopeTypeAndScopeId(String scopeType, Long scopeId);

    /**
     * 設定が無ければ既定値で作る（uq_bconf_scope に対する upsert。既にあれば何もしない）。
     * 同時更新でも一意制約違反にしないため、SELECT してから INSERT するのではなく 1 文で行う。
     * 時刻列は DB 格納基準（UTC 壁時計）に合わせ、NOW() ではなく {@code UTC_TIMESTAMP()} を使う（番人 RawSqlTimeColumnGuardTest・CMP-260909-1446）。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = "INSERT INTO budget_configs (scope_type, scope_id, approval_threshold, auto_record_payments, "
            + "budget_warning_threshold, budget_critical_threshold, version, created_at, updated_at) "
            + "VALUES (:scopeType, :scopeId, :threshold, TRUE, :warning, :critical, 0, UTC_TIMESTAMP(), UTC_TIMESTAMP()) "
            + "ON DUPLICATE KEY UPDATE id = id", nativeQuery = true)
    int insertDefaultIfAbsent(@Param("scopeType") String scopeType, @Param("scopeId") Long scopeId,
                              @Param("threshold") BigDecimal threshold, @Param("warning") short warning,
                              @Param("critical") short critical);
}
