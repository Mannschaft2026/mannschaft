package com.mannschaft.app.billing;

import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.UUID;

/** 通常契約saveから独立した価格照合3列の唯一の更新口。呼出元の短いTXに参加する。 */
public interface BillingContractPriceReconcileRepository extends Repository<BillingContractEntity, UUID> {
    /**
     * 初回照合の予定を耐久化する。同じ時刻の要求もµs単位で識別する。
     * 0件は、今回の保存価格による照合対象でない契約（未存在・削除・終了・必要参照なし）。
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
            UPDATE billing_contracts
               SET price_reconcile_requested_at = CASE
                     WHEN price_reconcile_requested_at IS NULL THEN :requestedAt
                     ELSE GREATEST(:requestedAt, DATE_ADD(price_reconcile_requested_at, INTERVAL 1 MICROSECOND))
                   END
             WHERE id = :contractId AND deleted_at IS NULL
               AND status IN ('ACTIVE', 'PAST_DUE')
               AND price_band_version_id IS NOT NULL AND billing_customer_id IS NOT NULL
               AND psp_subscription_ref IS NOT NULL AND psp_subscription_ref <> ''
            """, nativeQuery = true)
    int request(@Param("contractId") UUID contractId, @Param("requestedAt") Instant requestedAt);

    /** 対象行ロックと参照snapshot照合後、同じ業務世代・照合世代にだけ結果を反映する。 */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
            UPDATE billing_contracts
               SET price_reconcile_reason = :reason,
                   price_reconcile_checked_at = :checkedAt,
                   price_reconcile_requested_at = :requestedAt
             WHERE id = :contractId AND deleted_at IS NULL AND version = :expectedVersion
               AND price_reconcile_reason <=> :expectedReason
               AND price_reconcile_checked_at <=> :expectedCheckedAt
               AND price_reconcile_requested_at <=> :expectedRequestedAt
            """, nativeQuery = true)
    int complete(@Param("contractId") UUID contractId,
                 @Param("expectedVersion") long expectedVersion,
                 @Param("expectedReason") String expectedReason,
                 @Param("expectedCheckedAt") Instant expectedCheckedAt,
                 @Param("expectedRequestedAt") Instant expectedRequestedAt,
                 @Param("reason") String reason,
                 @Param("checkedAt") Instant checkedAt,
                 @Param("requestedAt") Instant requestedAt);
}
