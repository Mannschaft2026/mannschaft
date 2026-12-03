package com.mannschaft.app.payment.repository;

import com.mannschaft.app.payment.entity.MembershipEligibilityReconcileCursorEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

/**
 * 適格喪失の日次整合バッチのカーソル（シングルトン・固有キー）のリポジトリ（CMP-261203-1520）。
 * バッチは 1 インスタンスしか動かない（ShedLock）ため、行ロックは取らない。
 */
public interface MembershipEligibilityReconcileCursorRepository
        extends JpaRepository<MembershipEligibilityReconcileCursorEntity, UUID> {

    Optional<MembershipEligibilityReconcileCursorEntity> findByCursorKey(String cursorKey);
}
