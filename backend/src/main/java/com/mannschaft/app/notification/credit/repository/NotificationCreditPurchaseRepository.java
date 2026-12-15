package com.mannschaft.app.notification.credit.repository;

import com.mannschaft.app.notification.credit.entity.NotificationCreditPurchaseEntity;
import com.mannschaft.app.notification.credit.entity.NotificationCreditPurchaseStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 通知クレジット購入履歴リポジトリ。
 */
public interface NotificationCreditPurchaseRepository extends JpaRepository<NotificationCreditPurchaseEntity, Long> {

    /** 同じ購入を指す複数の Stripe イベントによる付与を直列化する。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM NotificationCreditPurchaseEntity p WHERE p.id = :purchaseId")
    Optional<NotificationCreditPurchaseEntity> findByIdForUpdate(@Param("purchaseId") Long purchaseId);

    Optional<NotificationCreditPurchaseEntity> findByIdempotencyKey(String idempotencyKey);

    /** 一意な操作キーで購入予約を収束させ、既に存在する場合は予約時の値を維持する。 */
    @Modifying
    @Query(value = """
            INSERT INTO notification_credit_purchases (
                organization_id, package_id, purchased_by_user_id, credits_granted, remaining_credits,
                price_jpy, stripe_customer_ref, customer_scope, hosted_checkout_return_url, idempotency_key,
                payment_status, alert_sent_30d, alert_sent_7d, created_at, updated_at)
            VALUES (:#{#purchase.organizationId}, :#{#purchase.packageId}, :#{#purchase.purchasedByUserId},
                :#{#purchase.creditsGranted}, 0, :#{#purchase.priceJpy}, :#{#purchase.stripeCustomerRef},
                :#{#purchase.customerScope}, :#{#purchase.hostedCheckoutReturnUrl}, :#{#purchase.idempotencyKey},
                'PENDING', FALSE, FALSE, CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6))
            ON DUPLICATE KEY UPDATE idempotency_key = idempotency_key
            """, nativeQuery = true)
    void reserveHostedIfAbsent(@Param("purchase") NotificationCreditPurchaseEntity purchase);
    @Query("""
            SELECT p.stripePaymentIntentId FROM NotificationCreditPurchaseEntity p
            WHERE p.savedCardId = :savedCardId
              AND p.paymentStatus = com.mannschaft.app.notification.credit.entity.NotificationCreditPurchaseStatus.PENDING
              AND p.stripePaymentIntentId IS NOT NULL
            """)
    List<String> findPendingPaymentIntentIdsForSavedCard(@Param("savedCardId") UUID savedCardId);

    /** Session だけを更新し、同時に反映された決済状態を上書きしない。 */
    @Modifying
    @Query("""
            UPDATE NotificationCreditPurchaseEntity p SET p.stripeCheckoutSessionId = :sessionId
            WHERE p.id = :purchaseId
              AND (p.stripeCheckoutSessionId IS NULL OR p.stripeCheckoutSessionId = :sessionId)
            """)
    int assignSessionIfCompatible(@Param("purchaseId") Long purchaseId, @Param("sessionId") String sessionId);

    /**
     * 組織の購入履歴を支払日昇順（FIFO）で取得する。
     *
     * @param organizationId 組織ID
     * @param status         絞り込むステータス
     * @return 購入履歴リスト
     */
    List<NotificationCreditPurchaseEntity> findByOrganizationIdAndPaymentStatusOrderByPaidAtAsc(
            Long organizationId, NotificationCreditPurchaseStatus status);

    /**
     * 組織の購入履歴を作成日降順で取得する（一覧表示用）。
     *
     * @param organizationId 組織ID
     * @return 購入履歴リスト
     */
    List<NotificationCreditPurchaseEntity> findByOrganizationIdOrderByCreatedAtDesc(Long organizationId);

    /**
     * 有効期限切れ対象（失効前）を取得する（有効期限切れバッチ用）。
     *
     * @param now        現在日時
     * @param status     ステータス（PAIDのみ対象）
     * @return 失効対象の購入リスト
     */
    List<NotificationCreditPurchaseEntity> findByExpiresAtBeforeAndPaymentStatusAndExpiredAtIsNull(
            LocalDateTime now, NotificationCreditPurchaseStatus status);

    /**
     * 30日前アラート対象を取得する（アラート未送信かつ有効期限30日以内）。
     *
     * @param start  有効期限の範囲開始（今）
     * @param end    有効期限の範囲終了（今+30日）
     * @param status ステータス（PAIDのみ対象）
     * @return 30日前アラート対象リスト
     */
    List<NotificationCreditPurchaseEntity> findByExpiresAtBetweenAndPaymentStatusAndAlertSent30dFalse(
            LocalDateTime start, LocalDateTime end, NotificationCreditPurchaseStatus status);

    /**
     * 7日前アラート対象を取得する（アラート未送信かつ有効期限7日以内）。
     *
     * @param start  有効期限の範囲開始（今）
     * @param end    有効期限の範囲終了（今+7日）
     * @param status ステータス（PAIDのみ対象）
     * @return 7日前アラート対象リスト
     */
    List<NotificationCreditPurchaseEntity> findByExpiresAtBetweenAndPaymentStatusAndAlertSent7dFalse(
            LocalDateTime start, LocalDateTime end, NotificationCreditPurchaseStatus status);
}
