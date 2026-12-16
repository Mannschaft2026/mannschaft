package com.mannschaft.app.notification.credit.service;

import com.mannschaft.app.billing.invoice.StripeWebhookPayloadFixture;
import com.mannschaft.app.notification.credit.entity.NotificationCreditPurchaseEntity;
import com.mannschaft.app.notification.credit.repository.NotificationCreditPurchaseRepository;
import com.mannschaft.app.payment.controller.StripeWebhookController;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.receipt.ReceiptScopeType;
import com.mannschaft.app.receipt.ReceiptScopes;
import com.mannschaft.app.receipt.entity.ReceiptIssuerSettingsEntity;
import com.mannschaft.app.receipt.repository.ReceiptIssuerSettingsRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.modulith.events.IncompleteEventPublications;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** 外側の処理が失敗しても購入予約が先に確定することを検証する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class NotificationCreditPurchaseReservationMySqlIT extends AbstractMySqlIntegrationTest {
    @Autowired private NotificationCreditPurchaseReservationService reservations;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private NotificationCreditPurchaseRepository purchases;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private StripeWebhookController stripeWebhook;
    @Autowired private ReceiptIssuerSettingsRepository issuerSettings;
    @Autowired private IncompleteEventPublications receiptReplay;
    @Value("${mannschaft.stripe.webhook-secret}") private String webhookSecret;
    private final String key = UUID.randomUUID().toString();
    private Long organizationId;
    private Long purchaseId;
    private Long testIssuerId;

    @AfterEach
    void cleanup() {
        if (purchaseId != null) {
            jdbc.update("DELETE FROM receipts WHERE source_type = 'NOTIFICATION_CREDIT_PURCHASE' AND source_ref = ?",
                    purchaseId.toString());
            jdbc.update("""
                    DELETE a FROM event_publication_attempts a JOIN event_publication p ON a.publication_id = p.id
                    WHERE p.listener_id = 'receipt.notification-credit-purchase-paid'
                      AND JSON_EXTRACT(p.serialized_event, '$.purchaseId') = ?
                    """, purchaseId);
            jdbc.update("""
                    DELETE FROM event_publication WHERE listener_id = 'receipt.notification-credit-purchase-paid'
                      AND JSON_EXTRACT(serialized_event, '$.purchaseId') = ?
                    """, purchaseId);
        }
        jdbc.update("DELETE FROM notification_credit_purchases WHERE idempotency_key = ?", key);
        if (organizationId != null) {
            jdbc.update("DELETE FROM organization_notification_balances WHERE organization_id = ?", organizationId);
            jdbc.update("DELETE FROM organizations WHERE id = ?", organizationId);
        }
        if (testIssuerId != null) {
            issuerSettings.deleteById(testIssuerId);
        }
    }

    @Test
    void 手動確定用のカード参照と確認段階を保持し未確定のIntentだけを取得する() {
        var cardId = UUID.randomUUID();
        var purchase = reservations.reserve(NotificationCreditPurchaseEntity.builder()
                .organizationId(1L).packageId(2L).purchasedByUserId(3L)
                .creditsGranted(100L).remainingCredits(0L).priceJpy(BigDecimal.valueOf(1000))
                .stripeCustomerRef("cus_org_1").customerScope("ORGANIZATION")
                .savedCardId(cardId).paymentMethodRef("pm_saved").paymentSessionDigest("payment-session")
                .paymentConfirmationStep(0).idempotencyKey(key).build());
        var transaction = new TransactionTemplate(transactionManager);

        assertThat(purchases.findPendingPaymentIntentIdsForSavedCard(cardId)).isEmpty();
        transaction.executeWithoutResult(status -> {
            var locked = purchases.findByIdForUpdate(purchase.getId()).orElseThrow();
            locked.assignPaymentIntent("pi_manual_saved");
            locked.recordPaymentActionRequested("first-action");
            locked.recordPaymentActionRequested("first-action");
        });

        var updated = purchases.findByIdempotencyKey(key).orElseThrow();
        assertThat(updated.getSavedCardId()).isEqualTo(cardId);
        assertThat(updated.getPaymentMethodRef()).isEqualTo("pm_saved");
        assertThat(updated.getPaymentConfirmationStep()).isEqualTo(1);
        assertThat(purchases.findPendingPaymentIntentIdsForSavedCard(cardId)).containsExactly("pi_manual_saved");
        assertThat(purchases.findPendingPaymentIntentIdsForSavedCard(UUID.randomUUID())).isEmpty();

        jdbc.update("UPDATE notification_credit_purchases SET payment_status = 'PAID' WHERE id = ?", purchase.getId());
        assertThat(purchases.findPendingPaymentIntentIdsForSavedCard(cardId)).isEmpty();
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

    @Test
    void 支払済み組織Sessionだけを保存前にも確定し並行再送で残高と領収書を重複させない() throws Exception {
        reserveWebhookPurchase("cus_org", null, null);
        initializeIssuerSettings();
        String reference = StripePaymentProvider.notificationCreditCheckoutReference(key);

        sendSession("checkout.session.completed", "cs_expected", "cus_org", "jpy", 1000, "unpaid", reference);
        sendSession("checkout.session.completed", "cs_expected", "cus_other", "jpy", 1000, "paid", reference);
        sendSession("checkout.session.completed", "cs_expected", "cus_org", "usd", 1000, "paid", reference);
        sendSession("checkout.session.completed", "cs_expected", "cus_org", "jpy", 999, "paid", reference);
        sendSession("checkout.session.completed", "cs_other", "cus_org", "jpy", 1000, "paid", "unrelated");
        assertThat(purchases.findById(purchaseId).orElseThrow().getRemainingCredits()).isZero();

        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> {
                start.await();
                sendSession("checkout.session.async_payment_succeeded", "cs_expected", "cus_org",
                        "jpy", 1000, "paid", reference);
                return null;
            });
            var second = executor.submit(() -> {
                start.await();
                sendSession("checkout.session.completed", "cs_expected", "cus_org", "jpy", 1000, "paid", reference);
                return null;
            });
            start.countDown();
            first.get(15, TimeUnit.SECONDS);
            second.get(15, TimeUnit.SECONDS);
        }
        sendSession("checkout.session.completed", "cs_other", "cus_org", "jpy", 1000, "paid", reference);

        assertThat(purchases.findById(purchaseId).orElseThrow().getStripeCheckoutSessionId()).isEqualTo("cs_expected");
        assertGrantedOnlyOnce();
    }

    @Test
    void 旧取引は保存済みSessionと円額が一致した場合に限り確定する() {
        reserveWebhookPurchase(null, "cs_legacy", null);
        initializeIssuerSettings();
        sendSession("checkout.session.completed", "cs_other", "cus_personal", "jpy", 1000, "paid", null);
        assertThat(purchases.findById(purchaseId).orElseThrow().getRemainingCredits()).isZero();

        sendSession("checkout.session.completed", "cs_legacy", "cus_personal", "jpy", 1000, "paid", null);
        assertGrantedOnlyOnce();
    }

    @Test
    void PaymentIntentの参照と受領金額を照合して付与する() {
        reserveWebhookPurchase("cus_org", null, "pi_expected");
        initializeIssuerSettings();
        sendIntent("pi_other", "cus_org", 1000);
        sendIntent("pi_expected", "cus_other", 1000);
        sendIntent("pi_expected", "cus_org", 999);
        assertThat(purchases.findById(purchaseId).orElseThrow().getRemainingCredits()).isZero();

        sendIntent("pi_expected", "cus_org", 1000);
        sendIntent("pi_expected", "cus_org", 1000);
        assertGrantedOnlyOnce();
    }

    @Test
    void 購入確定失敗は再送で回復し領収書だけの失敗は永続イベントから回復する() {
        reserveWebhookPurchase("cus_org", null, "pi_expected");
        initializeIssuerSettings();
        String purchaseTrigger = "ncp_reject_update_" + purchaseId;
        jdbc.execute("""
                CREATE TRIGGER %s BEFORE UPDATE ON notification_credit_purchases FOR EACH ROW
                BEGIN
                  IF NEW.id = %d AND NEW.payment_status = 'PAID' THEN
                    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'notification purchase test fault';
                  END IF;
                END
                """.formatted(purchaseTrigger, purchaseId));
        try {
            assertThatThrownBy(() -> sendIntent("pi_expected", "cus_org", 1000))
                    .isInstanceOf(StripeWebhookRetryableException.class);
            assertThat(purchases.findById(purchaseId).orElseThrow().getRemainingCredits()).isZero();
        } finally {
            jdbc.execute("DROP TRIGGER " + purchaseTrigger);
        }

        String receiptTrigger = "ncp_reject_receipt_" + purchaseId;
        jdbc.execute("""
                CREATE TRIGGER %s BEFORE INSERT ON receipts FOR EACH ROW
                BEGIN
                  IF NEW.source_type = 'NOTIFICATION_CREDIT_PURCHASE' AND NEW.source_ref = '%d' THEN
                    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'notification receipt test fault';
                  END IF;
                END
                """.formatted(receiptTrigger, purchaseId));
        try {
            sendIntent("pi_expected", "cus_org", 1000);
            await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
                assertThat(jdbc.queryForObject("""
                        SELECT COUNT(*) FROM event_publication_attempts a JOIN event_publication p ON p.id = a.publication_id
                        WHERE a.failure_code = 'LISTENER_FAILURE' AND p.completion_date IS NULL
                          AND p.listener_id = 'receipt.notification-credit-purchase-paid'
                          AND JSON_EXTRACT(p.serialized_event, '$.purchaseId') = ?
                        """, Long.class, purchaseId)).isEqualTo(1L);
            });
            assertThat(purchases.findById(purchaseId).orElseThrow().getRemainingCredits()).isEqualTo(100L);
        } finally {
            jdbc.execute("DROP TRIGGER " + receiptTrigger);
        }
        jdbc.update("""
                UPDATE event_publication SET publication_date = DATE_SUB(NOW(), INTERVAL 10 MINUTE)
                WHERE listener_id = 'receipt.notification-credit-purchase-paid'
                  AND JSON_EXTRACT(serialized_event, '$.purchaseId') = ?
                """, purchaseId);
        receiptReplay.resubmitIncompletePublicationsOlderThan(Duration.ofMinutes(5));
        assertGrantedOnlyOnce();
    }

    @Test
    void 同時再送は一つのHosted予約へ収束する() throws Exception {
        var candidate = NotificationCreditPurchaseEntity.builder()
                .organizationId(1L).packageId(2L).purchasedByUserId(3L)
                .creditsGranted(100L).priceJpy(BigDecimal.valueOf(1000))
                .stripeCustomerRef("cus_org_1").customerScope("ORGANIZATION")
                .hostedCheckoutReturnUrl("https://example.test/organizations/fixture/settings/notification-credits")
                .idempotencyKey(key).build();
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<Long> resend = () -> {
                start.await();
                return reservations.reserveHosted(candidate).getId();
            };
            var first = executor.submit(resend);
            var second = executor.submit(resend);
            start.countDown();
            assertThat(first.get(15, TimeUnit.SECONDS)).isEqualTo(second.get(15, TimeUnit.SECONDS));
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notification_credit_purchases WHERE idempotency_key = ?",
                Long.class, key)).isEqualTo(1L);
        assertThatThrownBy(() -> reservations.reserveHosted(candidate.toBuilder().purchasedByUserId(4L).build()))
                .isInstanceOf(com.mannschaft.app.common.BusinessException.class);
    }

    private void reserveWebhookPurchase(String customer, String session, String intent) {
        String slug = "ncp-" + key.substring(0, 12);
        jdbc.update("""
                INSERT INTO organizations
                  (name, org_type, visibility, hierarchy_visibility, supporter_enabled, version, slug)
                VALUES (?, 'OTHER', 'PUBLIC', 'NONE', 1, 0, ?)
                """, "通知購入試験", slug);
        organizationId = jdbc.queryForObject("SELECT id FROM organizations WHERE slug = ?", Long.class, slug);
        var purchase = NotificationCreditPurchaseEntity.builder()
                .organizationId(organizationId).packageId(2L).purchasedByUserId(1L)
                .creditsGranted(100L).remainingCredits(0L).priceJpy(BigDecimal.valueOf(1000))
                .stripeCustomerRef(customer).customerScope(customer == null ? null : "ORGANIZATION")
                .stripeCheckoutSessionId(session).stripePaymentIntentId(intent).idempotencyKey(key)
                .build();
        purchaseId = reservations.reserve(purchase).getId();
    }

    private void initializeIssuerSettings() {
        if (issuerSettings.findByScopeTypeAndScopeId(ReceiptScopeType.PLATFORM, ReceiptScopes.PLATFORM_SCOPE_ID)
                .isEmpty()) {
            testIssuerId = issuerSettings.saveAndFlush(ReceiptIssuerSettingsEntity.builder()
                    .scopeType(ReceiptScopeType.PLATFORM).scopeId(ReceiptScopes.PLATFORM_SCOPE_ID)
                    .issuerName("試験発行者").build()).getId();
        }
    }

    private void sendSession(String type, String session, String customer, String currency,
                             long amount, String status, String reference) {
        String object = """
                {"object":"checkout.session","id":"%s","mode":"payment","payment_intent":"pi_fixture",
                 "customer":"%s","currency":"%s","amount_total":%d,"payment_status":"%s",
                 "client_reference_id":"%s","metadata":{"notificationCreditPurchaseId":"%d"}}
                """.formatted(session, customer, currency, amount, status, reference, purchaseId);
        sendEvent(type, object);
    }

    private void sendIntent(String intent, String customer, long amount) {
        String object = """
                {"object":"payment_intent","id":"%s","status":"succeeded","customer":"%s",
                 "currency":"jpy","amount":1000,"amount_received":%d,
                 "metadata":{"notificationCreditPurchaseId":"%d"}}
                """.formatted(intent, customer, amount, purchaseId);
        sendEvent("payment_intent.succeeded", object);
    }

    private void sendEvent(String type, String object) {
        String payload = StripeWebhookPayloadFixture.event("evt_" + UUID.randomUUID(), type, object);
        var result = stripeWebhook.handleWebhook(payload, StripeWebhookPayloadFixture.signature(payload, webhookSecret));
        assertThat(result.getStatusCode().is2xxSuccessful()).isTrue();
    }

    private void assertGrantedOnlyOnce() {
        assertThat(jdbc.queryForObject("SELECT credit_balance FROM organization_notification_balances WHERE organization_id = ?",
                Long.class, organizationId)).isEqualTo(100L);
        assertThat(purchases.findById(purchaseId).orElseThrow().getRemainingCredits()).isEqualTo(100L);
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM receipts WHERE source_type = 'NOTIFICATION_CREDIT_PURCHASE' AND source_ref = ?
                    """, Long.class, purchaseId.toString())).isEqualTo(1L);
            // 本番の completion-mode: delete では、配信完了後にイベント行は残らない。
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM event_publication
                    WHERE listener_id = 'receipt.notification-credit-purchase-paid'
                      AND JSON_EXTRACT(serialized_event, '$.purchaseId') = ?
                    """, Long.class, purchaseId)).isZero();
        });
    }

}
