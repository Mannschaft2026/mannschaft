package com.mannschaft.app.notification.credit.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.UuidV7;
import com.mannschaft.app.notification.credit.error.NotificationCreditErrorCode;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.ByteBuffer;
import java.util.Optional;
import java.util.UUID;

/** 通知クレジット専用 Customer の作成と再利用を直列化する。 */
@Service
public class NotificationCreditCustomerService {
    private final JdbcTemplate jdbc;
    private final StripePaymentProvider stripe;
    private final TransactionTemplate transaction;

    public NotificationCreditCustomerService(JdbcTemplate jdbc, StripePaymentProvider stripe,
                                             PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.stripe = stripe;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public String resolve(Long organizationId) {
        // 外部呼び出し前にキーを確定し、応答喪失や後続トランザクションの失敗でも再利用する。
        transaction.executeWithoutResult(status -> {
            UUID id = UuidV7.generate();
            byte[] bytes = ByteBuffer.allocate(16).putLong(id.getMostSignificantBits())
                    .putLong(id.getLeastSignificantBits()).array();
            jdbc.update("""
                    INSERT INTO notification_credit_customers (id, organization_id, idempotency_key, created_at, updated_at)
                    VALUES (?, ?, ?, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                    ON DUPLICATE KEY UPDATE organization_id = organization_id
                    """, bytes, organizationId, "notification-credit-customer-" + id);
        });
        return transaction.execute(status -> {
            CustomerRow row = jdbc.queryForObject("""
                    SELECT stripe_customer_id, idempotency_key,
                           created_at < UTC_TIMESTAMP(6) - INTERVAL 23 HOUR AS retry_window_expired
                    FROM notification_credit_customers WHERE organization_id = ? FOR UPDATE
                    """, (rs, n) -> new CustomerRow(rs.getString(1), rs.getString(2),
                    rs.getBoolean(3)), organizationId);
            if (row.customerId() != null) {
                return row.customerId();
            }
            // Stripe の冪等キー保持期間を超えた不明な結果は自動再作成しない。
            if (row.retryWindowExpired()) {
                throw new BusinessException(NotificationCreditErrorCode.CHECKOUT_FAILED);
            }
            String customerId = stripe.createNotificationCreditCustomer(organizationId, row.key());
            jdbc.update("""
                    UPDATE notification_credit_customers
                    SET stripe_customer_id = ?, updated_at = UTC_TIMESTAMP(6)
                    WHERE organization_id = ?
                    """, customerId, organizationId);
            return customerId;
        });
    }

    /** 保存カードの取り外しは、作成や再紐付けを伴わずに既存 Customer を照合する。 */
    Optional<String> findExisting(Long organizationId) {
        return jdbc.query("""
                SELECT stripe_customer_id FROM notification_credit_customers
                WHERE organization_id = ? AND stripe_customer_id IS NOT NULL
                """, (rs, row) -> rs.getString(1), organizationId).stream().findFirst();
    }

    private record CustomerRow(String customerId, String key, boolean retryWindowExpired) { }
}
