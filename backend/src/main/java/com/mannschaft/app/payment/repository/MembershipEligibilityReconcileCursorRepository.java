package com.mannschaft.app.payment.repository;

import com.mannschaft.app.payment.entity.MembershipEligibilityReconcileCursorEntity;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * 適格喪失の日次整合バッチのカーソル（シングルトン・{@code id=1}）のリポジトリ（CMP-261203-1520）。
 * バッチは 1 インスタンスしか動かない（ShedLock）ため、行ロックは取らない。
 */
public interface MembershipEligibilityReconcileCursorRepository
        extends JpaRepository<MembershipEligibilityReconcileCursorEntity, Integer> {
}
