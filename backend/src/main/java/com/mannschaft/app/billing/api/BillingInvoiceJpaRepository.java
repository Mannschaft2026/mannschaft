package com.mannschaft.app.billing.api;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** V196 {@code billing_invoices} の JPA repository。 */
public interface BillingInvoiceJpaRepository extends JpaRepository<BillingInvoiceEntity, UUID> {

    Optional<BillingInvoiceEntity> findByPspInvoiceRef(String pspInvoiceRef);

    /** 承認済み初月から継続する単一品目の、後続未払い請求の候補を返す。 */
    @Query("""
            SELECT i.pspInvoiceRef
              FROM BillingInvoiceEntity i
             WHERE i.contractId = :contractId AND i.billingCustomerId = :customerId
               AND i.pspSubscriptionRef = :subscriptionId AND i.pspInvoiceRef <> :firstInvoiceId
               AND i.billingReason = 'subscription_cycle' AND i.status IN ('OPEN', 'UNCOLLECTIBLE')
               AND i.paidAt IS NULL AND i.deletedAt IS NULL AND i.currency = 'JPY' AND i.totalAmount > 0
               AND EXISTS (
                   SELECT l.id FROM BillingInvoiceLineEntity l
                    WHERE l.invoiceId = i.id AND l.periodStart >= :nextPeriodStart AND l.periodEnd > l.periodStart
                      AND l.stripePriceRef IS NOT NULL AND l.quantity > 0 AND l.amountIncludingTax = i.totalAmount
               )
               AND (SELECT COUNT(l.id) FROM BillingInvoiceLineEntity l WHERE l.invoiceId = i.id) = 1
            """)
    List<String> findLaterUnpaidRenewalRefs(@Param("contractId") UUID contractId, @Param("customerId") UUID customerId,
                                          @Param("subscriptionId") String subscriptionId,
                                          @Param("firstInvoiceId") String firstInvoiceId,
                                          @Param("nextPeriodStart") Instant nextPeriodStart);

}
