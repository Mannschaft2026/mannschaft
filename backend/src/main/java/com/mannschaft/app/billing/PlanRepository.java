package com.mannschaft.app.billing;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/**
 * F20.1: プランリポジトリ（{@code plans}・マスタ例外・非テナント）。
 *
 * <p>このフェーズでは Repo 骨格のみ（プラン提示 Service・CRUD Service は別部隊）。</p>
 */
public interface PlanRepository extends JpaRepository<PlanEntity, String> {

    /** 価格改定がまだ0件でも、商品行を基点として作成を直列化する。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM PlanEntity p WHERE p.planKey = :key")
    Optional<PlanEntity> findForPriceRevisionUpdate(@Param("key") String key);

    /** プラン一覧表示用（enabled のみ・sort_order 昇順）。 */
    List<PlanEntity> findByEnabledTrueOrderBySortOrderAsc();
}
