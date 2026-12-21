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
            UPDATE BillingContractEntity c
               SET c.priceReconcileRequestedAt = CASE
                     WHEN c.priceReconcileRequestedAt IS NULL OR c.priceReconcileRequestedAt < :requestedAt
                       THEN :requestedAt
                     ELSE timestampadd(nanosecond, 1000, c.priceReconcileRequestedAt)
                   END
             WHERE c.id = :contractId AND c.deletedAt IS NULL
               AND c.status IN (com.mannschaft.app.billing.ContractStatus.ACTIVE,
                                com.mannschaft.app.billing.ContractStatus.PAST_DUE)
               AND c.priceBandVersionId IS NOT NULL AND c.billingCustomerId IS NOT NULL
               AND c.pspSubscriptionRef IS NOT NULL AND c.pspSubscriptionRef <> ''
            """)
    int request(@Param("contractId") UUID contractId, @Param("requestedAt") Instant requestedAt);

    /** 対象行ロックと参照snapshot照合後、同じ業務世代・照合世代にだけ結果を反映する。時刻はJPAのUTCマッピングを通す。 */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
            UPDATE BillingContractEntity c
               SET c.priceReconcileReason = :reason,
                   c.priceReconcileCheckedAt = :checkedAt,
                   c.priceReconcileRequestedAt = :requestedAt
             WHERE c.id = :contractId AND c.deletedAt IS NULL AND c.version = :expectedVersion
               AND c.priceReconcileReason IS NOT DISTINCT FROM :expectedReason
               AND c.priceReconcileCheckedAt IS NOT DISTINCT FROM :expectedCheckedAt
               AND c.priceReconcileRequestedAt IS NOT DISTINCT FROM :expectedRequestedAt
            """)
    int complete(@Param("contractId") UUID contractId,
                 @Param("expectedVersion") long expectedVersion,
                 @Param("expectedReason") String expectedReason,
                 @Param("expectedCheckedAt") Instant expectedCheckedAt,
                 @Param("expectedRequestedAt") Instant expectedRequestedAt,
                 @Param("reason") String reason,
                 @Param("checkedAt") Instant checkedAt,
                 @Param("requestedAt") Instant requestedAt);
}
