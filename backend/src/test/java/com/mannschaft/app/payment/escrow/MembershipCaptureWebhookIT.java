package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.billing.invoice.StripeWebhookPayloadFixture;
import com.mannschaft.app.payment.PaymentItemType;
import com.mannschaft.app.payment.PaymentMethod;
import com.mannschaft.app.payment.PaymentStatus;
import com.mannschaft.app.payment.PayerRelationship;
import com.mannschaft.app.payment.StripeWebhookEventRepository;
import com.mannschaft.app.payment.WebhookIdempotencyService;
import com.mannschaft.app.payment.WebhookProcessStatus;
import com.mannschaft.app.payment.connect.ConnectAccountEntity;
import com.mannschaft.app.payment.connect.ConnectAccountRepository;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.entity.MemberPaymentEntity;
import com.mannschaft.app.payment.entity.MembershipSubscriptionEntity;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.payment.repository.MemberPaymentRepository;
import com.mannschaft.app.payment.repository.MembershipSubscriptionRepository;
import com.mannschaft.app.payment.repository.PaymentItemRepository;
import com.mannschaft.app.payment.BillingInterval;
import com.mannschaft.app.payment.MembershipSubscriptionStatus;
import com.mannschaft.app.payment.service.MemberPaymentService;
import com.mannschaft.app.payment.service.MembershipApprovalAttemptStore;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 署名済みplatform Webhookと実MySQLで会費投影と記帳のcommitを確認する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class MembershipCaptureWebhookIT extends AbstractMySqlIntegrationTest {
    private static final long PAYER = 926_122_401L;
    private static final long BENEFICIARY = 926_122_402L;
    @Autowired private MockMvc mvc;
    @Autowired private TransactionTemplate transactions;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ConnectAccountRepository accounts;
    @Autowired private EscrowTransactionRepository escrows;
    @Autowired private LedgerEntryRepository ledger;
    @Autowired private MemberPaymentRepository payments;
    @Autowired private MemberPaymentService memberPaymentService;
    @Autowired private PaymentItemRepository items;
    @Autowired private MembershipSubscriptionRepository subscriptions;
    @Autowired private StripeWebhookEventRepository webhookEvents;
    @Autowired private WebhookIdempotencyService idempotency;
    @Autowired private MembershipApprovalAttemptStore attempts;
    @PersistenceContext private EntityManager em;
    @Value("${mannschaft.stripe.webhook-secret}") private String secret;

    private Long orgId;
    private UUID accountId;
    private UUID escrowId;
    private UUID subscriptionId;
    private Long itemId;
    private Long paymentId;
    private UUID attemptId;
    private final String nonce = UUID.randomUUID().toString().substring(0, 12);
    private final String paymentIntentId = "pi_" + nonce;
    private final String eventId = "evt_" + nonce;
    private final String customerId = "cus_" + nonce;

    @Test
    void 署名済み会費確定は仕訳と一度だけコミットする() throws Exception {
        seed(false, EscrowStatus.AUTHORIZED);
        var result = postSucceeded(1025L);
        result.andExpect(status().isOk());

        assertCommittedPayment(null);
        assertThat(memberPaymentService.getConnectCheckoutStatus(itemId, paymentId, PAYER).status()).isEqualTo("PAID");
        var first = payments.findById(paymentId).orElseThrow().getPaidAt();
        postSucceeded(1025L).andExpect(status().isOk());
        assertCommittedPayment(first);
    }

    @Test
    void 継続加入の既存会費が反映できなければ売上と仕訳もロールバックされ再送で成立する() throws Exception {
        seed(true, EscrowStatus.AUTHORIZED);
        jdbc.update("UPDATE payment_items SET deleted_at = NOW() WHERE id = ?", itemId);
        postSucceeded(1025L).andExpect(status().is5xxServerError());

        assertThat(escrows.findById(escrowId).orElseThrow().getStatus()).isEqualTo(EscrowStatus.AUTHORIZED);
        assertThat(ledger.findByEscrowTransactionIdOrderByCreatedAtAsc(escrowId)).isEmpty();
        assertThat(payments.findById(paymentId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(subscriptions.findById(subscriptionId).orElseThrow().getStatus()).isEqualTo(MembershipSubscriptionStatus.PENDING);
        assertThat(webhookEvents.findByEventId(eventId).orElseThrow().getProcessStatus()).isNotEqualTo(WebhookProcessStatus.PROCESSED);
        assertNoNotificationOrRefund();

        jdbc.update("UPDATE payment_items SET deleted_at = NULL WHERE id = ?", itemId);
        postSucceeded(1025L).andExpect(status().isOk());
        assertCommittedPayment(null);
        var subscription = subscriptions.findById(subscriptionId).orElseThrow();
        assertThat(subscription.getStatus()).isEqualTo(MembershipSubscriptionStatus.ACTIVE);
        var first = payments.findById(paymentId).orElseThrow().getPaidAt();
        postSucceeded(1025L).andExpect(status().isOk());
        assertCommittedPayment(first);
        assertThat(subscriptions.findById(subscriptionId).orElseThrow().getCurrentPeriodStart())
                .isEqualTo(subscription.getCurrentPeriodStart());
    }

    @Test
    void 旧確定Webhookの再配送は一致する金額の会費だけを回収し仕訳を増やさない() throws Exception {
        seed(false, EscrowStatus.CAPTURED);
        idempotency.tryBegin(eventId, "payment_intent.succeeded", false);
        idempotency.markProcessed(eventId, WebhookProcessStatus.PROCESSED);

        postSucceeded(1024L).andExpect(status().isOk());
        assertThat(payments.findById(paymentId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(ledger.findByEscrowTransactionIdOrderByCreatedAtAsc(escrowId)).hasSize(3);

        postSucceeded(1025L).andExpect(status().isOk());
        assertCommittedPayment(null);
    }

    @Test
    void 返金済みエスクローには成功の再配送でも会費を反映しない() throws Exception {
        seed(false, EscrowStatus.REFUNDED);
        idempotency.tryBegin(eventId, "payment_intent.succeeded", false);
        idempotency.markProcessed(eventId, WebhookProcessStatus.PROCESSED);

        postSucceeded(1025L).andExpect(status().isOk());

        assertThat(escrows.findById(escrowId).orElseThrow().getStatus()).isEqualTo(EscrowStatus.REFUNDED);
        assertThat(payments.findById(paymentId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(ledger.findByEscrowTransactionIdOrderByCreatedAtAsc(escrowId)).isEmpty();
    }

    @Test
    void 正規の承認試行に紐づく初回会費はStripeから先着しても連結後に確定できる() throws Exception {
        seed(true, EscrowStatus.AUTHORIZED);
        attemptId = UUID.randomUUID();
        var snapshot = """
                {"itemId":%d,"payerId":%d,"beneficiaryId":%d,"customerId":"%s",
                 "fee":{"chargeAmount":1025},"charge":{"stripeAccountId":"acct_%s"}}
                """.formatted(itemId, PAYER, BENEFICIARY, customerId, nonce);
        attempts.prepare(new MembershipApprovalAttemptStore.Attempt(attemptId, UUID.randomUUID(), "SUBSCRIBE",
                itemId, BENEFICIARY, PAYER, "a".repeat(64), snapshot, "PREPARED", null, null));
        assertThat(attempts.advance(attemptId, "PREPARED", "RESERVED", null, null)).isTrue();
        assertThat(attempts.advance(attemptId, "RESERVED", "CONSUMING", null, null)).isTrue();
        assertThat(attempts.advance(attemptId, "CONSUMING", "AUTHORIZED", null, null)).isTrue();
        assertThat(attempts.advance(attemptId, "AUTHORIZED", "STARTED", null, null)).isTrue();
        jdbc.update("UPDATE escrow_transactions SET stripe_payment_intent_id = NULL WHERE id = ?", bytes(escrowId));

        postSucceeded(1025L, "membership-initial-" + attemptId).andExpect(status().is5xxServerError());
        assertThat(webhookEvents.findByEventId(eventId).orElseThrow().getProcessStatus()).isEqualTo(WebhookProcessStatus.FAILED);
        assertThat(payments.findById(paymentId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(ledger.findByEscrowTransactionIdOrderByCreatedAtAsc(escrowId)).isEmpty();
        assertNoNotificationOrRefund();

        jdbc.update("UPDATE escrow_transactions SET stripe_payment_intent_id = ? WHERE id = ?", paymentIntentId, bytes(escrowId));
        postSucceeded(1025L, "membership-initial-" + attemptId).andExpect(status().isOk());
        assertCommittedPayment(null);
        assertThat(subscriptions.findById(subscriptionId).orElseThrow().getStatus()).isEqualTo(MembershipSubscriptionStatus.ACTIVE);
    }

    private org.springframework.test.web.servlet.ResultActions postSucceeded(long received) throws Exception {
        return postSucceeded(received, null);
    }

    private org.springframework.test.web.servlet.ResultActions postSucceeded(long received, String requestKey) throws Exception {
        String payload = StripeWebhookPayloadFixture.event(eventId, "payment_intent.succeeded", """
                {"object":"payment_intent","id":"%s","status":"succeeded","currency":"jpy",
                 "amount":1025,"amount_received":%d,"customer":"%s","metadata":{},
                 "transfer_data":{"destination":"acct_%s"}}
                """.formatted(paymentIntentId, received, customerId, nonce));
        if (requestKey != null) {
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            var body = mapper.readTree(payload);
            ((com.fasterxml.jackson.databind.node.ObjectNode) body.path("request")).put("idempotency_key", requestKey);
            payload = mapper.writeValueAsString(body);
        }
        return mvc.perform(post("/api/v1/webhooks/stripe").contentType(MediaType.APPLICATION_JSON).content(payload)
                .header("Stripe-Signature", StripeWebhookPayloadFixture.signature(payload, secret)));
    }

    private void assertCommittedPayment(LocalDateTime firstPaidAt) {
        var payment = payments.findById(paymentId).orElseThrow();
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.PAID);
        assertThat(payment.getPaidAt()).isNotNull();
        if (firstPaidAt != null) assertThat(payment.getPaidAt()).isEqualTo(firstPaidAt);
        assertThat(payment.getPayerUserId()).isEqualTo(PAYER);
        assertThat(payment.getUserId()).isEqualTo(BENEFICIARY);
        assertThat(payment.getAmountPaid()).isEqualByComparingTo("1000");
        assertThat(payment.getEscrowTransactionId()).isEqualTo(escrowId);
        assertThat(webhookEvents.findByEventId(eventId).orElseThrow().getProcessStatus()).isEqualTo(WebhookProcessStatus.PROCESSED);
        assertThat(escrows.findById(escrowId).orElseThrow().getStatus()).isEqualTo(EscrowStatus.CAPTURED);
        assertThat(ledger.findByEscrowTransactionIdOrderByCreatedAtAsc(escrowId)).hasSize(3);
        assertNoNotificationOrRefund();
    }

    private void assertNoNotificationOrRefund() {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE user_id IN (?, ?)",
                Long.class, PAYER, BENEFICIARY)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM refunds WHERE escrow_transaction_id = ?",
                Long.class, bytes(escrowId))).isZero();
    }

    private void seed(boolean recurring, EscrowStatus escrowStatus) {
        transactions.executeWithoutResult(tx -> {
            orgId = TeamOrgFixtureHelper.insertOrganization(em, "売上確定試練", "capture-" + nonce);
            MembershipTestHelper.insertActiveUser(em, PAYER);
            MembershipTestHelper.insertActiveUser(em, BENEFICIARY);
            accountId = accounts.saveAndFlush(ConnectAccountEntity.builder().scopeKind(ScopeKind.ORG).scopeId(orgId)
                    .organizationId(orgId).stripeAccountId("acct_" + nonce).payoutsEnabled(true).build()).getId();
            itemId = items.saveAndFlush(PaymentItemEntity.builder().organizationId(orgId).name("会費")
                    .type(PaymentItemType.MONTHLY_FEE).isRecurring(recurring).billingInterval(recurring ? BillingInterval.MONTHLY : null)
                    .amount(BigDecimal.valueOf(1000)).currency("JPY").build()).getId();
            var escrow = escrows.saveAndFlush(EscrowTransactionEntity.builder().sourceKind(EscrowSourceKind.MEMBERSHIP)
                    .sourceId(itemId).sourceParticipantId(BENEFICIARY).captureMode(EscrowCaptureMode.AUTOMATIC)
                    .payerScopeKind(ScopeKind.USER).payerScopeId(PAYER).payerStripeCustomerId(customerId)
                    .payeeKind(ScopeKind.ORG).payeeConnectAccountId(accountId).organizationId(orgId).currency("JPY")
                    .faceAmount(1000L).amount(1025L).applicationFeeAmount(50L).feePolicyKey("DEFAULT")
                    .stripePaymentIntentId(paymentIntentId).status(escrowStatus)
                    .capturedAt(escrowStatus == EscrowStatus.CAPTURED ? LocalDateTime.now() : null).build());
            escrowId = escrow.getId();
            if (recurring) {
                subscriptionId = subscriptions.saveAndFlush(MembershipSubscriptionEntity.builder().organizationId(orgId)
                        .paymentItemId(itemId).beneficiaryUserId(BENEFICIARY).payerUserId(PAYER).scopeKind(ScopeKind.ORG)
                        .scopeId(orgId).payeeConnectAccountId(accountId).stripeCustomerId(customerId)
                        .billingInterval(BillingInterval.MONTHLY).billingAnchorDay((short) 1).status(MembershipSubscriptionStatus.PENDING)
                        .feePolicyKey("DEFAULT").faceAmount(1000).currency("JPY").cancelAtPeriodEnd(false).build()).getId();
            }
            paymentId = payments.saveAndFlush(MemberPaymentEntity.builder().userId(BENEFICIARY).payerUserId(PAYER)
                    .payerRelationship(PayerRelationship.GUARDIAN).paymentItemId(itemId).amountPaid(BigDecimal.valueOf(1000))
                    .currency("JPY").paymentMethod(PaymentMethod.STRIPE).status(PaymentStatus.PENDING).escrowTransactionId(escrowId)
                    .membershipSubscriptionId(subscriptionId).build()).getId();
            if (escrowStatus == EscrowStatus.CAPTURED) {
                ledger.saveAll(LedgerEntryBuilder.forTransaction(escrowId, "JPY")
                        .debit(LedgerEntryType.CAPTURE, LedgerAccount.ESCROW, 1025L, paymentIntentId)
                        .credit(LedgerEntryType.TRANSFER_OUT, LedgerAccount.PAYEE, 975L, paymentIntentId)
                        .credit(LedgerEntryType.FEE, LedgerAccount.PLATFORM_FEE, 50L, paymentIntentId).build());
            }
        });
    }

    @AfterEach
    void cleanup() {
        if (escrowId == null) return;
        byte[] escrowBytes = bytes(escrowId);
        transactions.executeWithoutResult(tx -> {
            jdbc.update("DELETE FROM stripe_webhook_events WHERE event_id = ?", eventId);
            if (attemptId != null) jdbc.update("DELETE FROM membership_approval_attempts WHERE id = ?", bytes(attemptId));
            jdbc.update("DELETE FROM ledger_entries WHERE escrow_transaction_id = ?", escrowBytes);
            jdbc.update("DELETE FROM member_payments WHERE id = ?", paymentId);
            if (subscriptionId != null) jdbc.update("DELETE FROM membership_subscriptions WHERE id = ?", bytes(subscriptionId));
            jdbc.update("DELETE FROM escrow_transactions WHERE id = ?", escrowBytes);
            jdbc.update("DELETE FROM payment_items WHERE id = ?", itemId);
            jdbc.update("DELETE FROM connect_accounts WHERE id = ?", bytes(accountId));
            jdbc.update("DELETE FROM users WHERE id IN (?, ?)", PAYER, BENEFICIARY);
            jdbc.update("DELETE FROM organizations WHERE id = ?", orgId);
        });
    }

    private byte[] bytes(UUID id) {
        return ByteBuffer.allocate(16).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array();
    }
}
