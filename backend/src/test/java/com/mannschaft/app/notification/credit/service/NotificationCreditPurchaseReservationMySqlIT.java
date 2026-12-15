package com.mannschaft.app.notification.credit.service;

import com.mannschaft.app.notification.credit.entity.NotificationCreditPurchaseEntity;
import com.mannschaft.app.notification.credit.repository.NotificationCreditPurchaseRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 外側の処理が失敗しても購入予約が先に確定することを検証する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class NotificationCreditPurchaseReservationMySqlIT extends AbstractMySqlIntegrationTest {
    @Autowired private NotificationCreditPurchaseReservationService reservations;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private NotificationCreditPurchaseRepository purchases;
    @Autowired private JdbcTemplate jdbc;
    private final String key = UUID.randomUUID().toString();

    @AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM notification_credit_purchases WHERE idempotency_key = ?", key);
    }

    @Test
    void 外側の失敗後も購入とCustomerとキーが残る() {
        var purchase = NotificationCreditPurchaseEntity.builder()
                .organizationId(1L).packageId(2L).purchasedByUserId(3L)
                .creditsGranted(100L).remainingCredits(0L).priceJpy(BigDecimal.valueOf(1000))
                .stripeCustomerRef("cus_org_1").customerScope("ORGANIZATION")
                .idempotencyKey(key).build();
        var outer = new TransactionTemplate(transactionManager);
        assertThatThrownBy(() -> outer.executeWithoutResult(status -> {
            var reserved = reservations.reserve(purchase);
            assertThat(reserved.getId()).isNotNull();
            throw new IllegalStateException("Session 発行に失敗");
        })).isInstanceOf(IllegalStateException.class);
        var rows = jdbc.queryForList("""
                SELECT stripe_customer_ref, customer_scope, stripe_checkout_session_id
                FROM notification_credit_purchases WHERE idempotency_key = ?
                """, key);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("stripe_customer_ref")).isEqualTo("cus_org_1");
        assertThat(rows.get(0).get("customer_scope")).isEqualTo("ORGANIZATION");
        assertThat(rows.get(0).get("stripe_checkout_session_id")).isNull();
    }
    @Test
    void Session保存は決済状態を変えず別Sessionへの変更を拒否する() {
        var purchase = NotificationCreditPurchaseEntity.builder()
                .organizationId(1L).packageId(2L).purchasedByUserId(3L)
                .creditsGranted(100L).remainingCredits(0L).priceJpy(BigDecimal.valueOf(1000))
                .stripeCustomerRef("cus_org_1").customerScope("ORGANIZATION")
                .idempotencyKey(key).build();
        var reserved = reservations.reserve(purchase);
        jdbc.update("UPDATE notification_credit_purchases SET payment_status = 'PAID' WHERE id = ?", reserved.getId());
        var transaction = new TransactionTemplate(transactionManager);
        Integer firstUpdate = transaction.execute(status -> purchases.assignSessionIfCompatible(reserved.getId(), "cs_1"));
        Integer conflictingUpdate = transaction.execute(status -> purchases.assignSessionIfCompatible(reserved.getId(), "cs_other"));
        assertThat(firstUpdate).isEqualTo(1);
        assertThat(conflictingUpdate).isZero();
        var row = jdbc.queryForMap("SELECT payment_status, stripe_checkout_session_id FROM notification_credit_purchases WHERE id = ?",
                reserved.getId());
        assertThat(row.get("payment_status")).isEqualTo("PAID");
        assertThat(row.get("stripe_checkout_session_id")).isEqualTo("cs_1");
    }

}
