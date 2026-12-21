package com.mannschaft.app.payment.escrow;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * F22.1 謝礼決済: 返金記録リポジトリ。
 *
 * <p>返金レコードの参照・集計は {@code ConnectChargeService} / {@code EscrowRefundController} 系から利用される。</p>
 */
public interface RefundRepository extends JpaRepository<RefundEntity, UUID> {

    /** 取引に紐づく返金記録を取得する。 */
    List<RefundEntity> findByEscrowTransactionId(UUID escrowTransactionId);

    /** Stripe Refund ID（re_xxx）から逆引きする（Webhook ハンドラ用）。 */
    Optional<RefundEntity> findByStripeRefundId(String stripeRefundId);

    Optional<RefundEntity> findByEscrowRefundAttemptId(UUID escrowRefundAttemptId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM RefundEntity r WHERE r.id = :id")
    Optional<RefundEntity> findByIdForUpdate(@Param("id") UUID id);
}
