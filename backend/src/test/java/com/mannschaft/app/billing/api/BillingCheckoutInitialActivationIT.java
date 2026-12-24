package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.BillingContractEntity;
import com.mannschaft.app.billing.BillingPriceVersionStatus;
import com.mannschaft.app.billing.ContractKind;
import com.mannschaft.app.billing.ContractStatus;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.EntitlementSourceKind;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mannschaft.app.billing.invoice.StripeWebhookPayloadFixture;
import com.mannschaft.app.payment.StripeWebhookEventRepository;
import com.mannschaft.app.payment.WebhookProcessStatus;
import com.stripe.model.Invoice;
import com.stripe.net.Webhook;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.assertj.core.api.Assertions.*;

/** Stripe の外部証拠以外は実 MySQL・実 invoice 投影と権利発行を通す。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class BillingCheckoutInitialActivationIT extends AbstractBillingPlanChangeApiIT {
    @Autowired BillingCheckoutAttemptTransactionService attemptTransactions;
    @Autowired BillingInvoiceJpaRepository invoices;
    @Autowired BillingInvoiceLineJpaRepository invoiceLines;
    @Autowired StripeWebhookEventRepository events;
    @Value("${mannschaft.stripe.webhook-secret}") String webhookSecret;
    UUID attemptId, quoteId, approvalId;
    Instant next;
    String customerRef;

    @BeforeEach void setup() {
        userId = insertUser("approved-initial"); customerId = insertCustomer(userId);
        fromBandId = insertBand(FROM_PLAN_KEY, FROM_AMOUNT, BillingPriceVersionStatus.ACTIVE, FROM_STRIPE_PRICE_REF, 1, null);
        customerRef = "cus_pr6b1_" + userId;
        next = java.time.LocalDate.now(clock.withZone(ZoneId.of("Asia/Tokyo"))).withDayOfMonth(1).plusMonths(1)
                .atStartOfDay(ZoneId.of("Asia/Tokyo")).toInstant();
        quoteId = UUID.randomUUID(); approvalId = UUID.randomUUID();
        transactionTemplate.executeWithoutResult(tx -> {
            var contract = BillingContractEntity.builder().scopeKind(EntitlementScopeKind.USER).scopeId(userId)
                    .contractKind(ContractKind.ADDON).featureKey(FEATURE_KEY).status(ContractStatus.PENDING)
                    .priceJpySnapshot(3300).memberCountSnapshot(1).priceBandVersionId(fromBandId).billingCustomerId(customerId)
                    .stripeCheckoutSessionRef("cs_initial_it_" + userId).contractedAt(LocalDateTime.now(clock))
                    .createdBy(userId).payerUserId(userId).version(0L).build();
            entityManager.persist(contract); entityManager.flush(); contractId = contract.getId();
            String snapshot = """
                    {"scopeKind":"USER","scopeId":%d,"stripeTaxRate":"txr_fixture","priceBandVersionId":"%s",
                     "initial":{"amountIncludingTax":852,"amountExcludingTax":774,"taxAmount":78,
                                "taxName":"消費税","taxRateBasisPoints":1000},
                     "monthly":{"taxName":"消費税","taxRateBasisPoints":1000}}
                    """.formatted(userId, fromBandId);
            var attempt = BillingCheckoutAttemptEntity.builder().quoteId(quoteId).approvalId(approvalId).contractId(contractId)
                    .actorId(userId).sessionHash("a".repeat(64)).quoteSnapshot(snapshot).stripeCustomerRef(customerRef)
                    .stripePriceRef(FROM_STRIPE_PRICE_REF).initialAmount(852L).monthlyAmount(3300L).currency("JPY").nextStartAt(next)
                    .stripeSessionRef("cs_initial_it_" + userId).stripeInitialIntentRef("pi_initial_it_" + userId)
                    .stripeInitialInvoiceRef("in_initial_it_" + userId).stripePaymentMethodRef("pm_initial_it_" + userId)
                    .verifiedCheckoutEventRef("evt_initial_it_" + userId).stripeLivemode(false)
                    .status(BillingCheckoutAttemptStatus.SCHEDULE_CREATING).createdAt(clock.instant()).updatedAt(clock.instant()).build();
            entityManager.persist(attempt); entityManager.flush(); attemptId = attempt.getId();
        });
    }
    @AfterEach void cleanup() {
        transactionTemplate.executeWithoutResult(tx -> {
            entityManager.createNativeQuery("DELETE FROM stripe_webhook_events WHERE event_id = :eventId")
                    .setParameter("eventId", paidEventId()).executeUpdate();
            entityManager.createNativeQuery("DELETE FROM billing_invoice_lines WHERE invoice_id IN (SELECT id FROM billing_invoices WHERE scope_id = :id)").setParameter("id", userId).executeUpdate();
            entityManager.createNativeQuery("DELETE FROM billing_invoices WHERE scope_id = :id").setParameter("id", userId).executeUpdate();
            entityManager.createNativeQuery("DELETE FROM billing_checkout_approval_attempts WHERE actor_id = :id").setParameter("id", userId).executeUpdate();
        });
        cleanupScope();
    }
    @Test
    void invoice先着でもSchedule確定まで権利は発行されない() throws Exception {
        postPaidInvoice();
        assertPending();
        assertProjectedInvoice();
        attachSchedule();
        assertActiveOnce();
    }

    @Test
    void Schedule先着でも正の初回invoiceまで権利は発行されない() throws Exception {
        attachSchedule();
        assertPending();
        assertThat(invoices.findByPspInvoiceRef(invoiceRef())).isEmpty();
        postPaidInvoice();
        assertActiveOnce();
    }

    private void postPaidInvoice() throws Exception {
        String line = StripeWebhookPayloadFixture.lineObject("il_initial_it_" + userId, "初回", 1, 852, 0, 77, true, 1000);
        var invoice = (ObjectNode) objectMapper.readTree(StripeWebhookPayloadFixture.invoiceObject(
                invoiceRef(), customerRef, null, "paid", "jpy", 852, 0, 77, 852, line));
        invoice.put("billing_reason", "manual").put("amount_paid", 852).put("amount_remaining", 0);
        invoice.putObject("metadata").put("billingCheckoutAttemptId", attemptId.toString())
                .put("billingContractId", contractId.toString());
        String payload = StripeWebhookPayloadFixture.event(paidEventId(), "invoice.paid", invoice.toString());
        String signature = StripeWebhookPayloadFixture.signature(payload, webhookSecret);
        var official = (Invoice) Webhook.constructEvent(payload, signature, webhookSecret)
                .getDataObjectDeserializer().getObject().orElseThrow();
        var officialLines = spy(official.getLines());
        doReturn(officialLines.getData()).when(officialLines).autoPagingIterable();
        official.setLines(officialLines);

        try (var stripe = mockStatic(Invoice.class)) {
            stripe.when(() -> Invoice.retrieve(invoiceRef())).thenReturn(official);
            mockMvc.perform(post("/api/v1/webhooks/stripe")
                            .header("Stripe-Signature", signature)
                            .contentType("application/json").content(payload))
                    .andExpect(status().isOk());
            stripe.verify(() -> Invoice.retrieve(invoiceRef()));
        }
    }

    private String invoiceRef() {
        return "in_initial_it_" + userId;
    }

    private String paidEventId() {
        return "evt_initial_paid_it_" + userId;
    }

    private void attachSchedule() {
        var metadata = Map.ofEntries(Map.entry("billingCheckoutAttemptId", attemptId.toString()), Map.entry("billingContractId", contractId.toString()),
                Map.entry("billingQuoteId", quoteId.toString()), Map.entry("billingApprovalId", approvalId.toString()),
                Map.entry("scopeKind", "USER"), Map.entry("scopeId", userId.toString()), Map.entry("initialAmount", "852"),
                Map.entry("monthlyAmount", "3300"), Map.entry("nextStart", Long.toString(next.getEpochSecond())),
                Map.entry("stripePrice", FROM_STRIPE_PRICE_REF), Map.entry("stripeTaxRate", "txr_fixture"),
                Map.entry("taxBasisPoints", "1000"), Map.entry("taxName", "消費税"));
        attemptTransactions.acceptVerifiedSchedule(attemptId, new BillingCheckoutAttemptTransactionService.VerifiedScheduleEvidence(
                "sched_initial_it_" + userId, "not_started", customerRef, "pm_initial_it_" + userId, FROM_STRIPE_PRICE_REF,
                true, "jpy", 3300L, "month", next, "txr_fixture", false, null, metadata));
    }
    private void assertPending() {
        assertThat(billingContractRepository.findByIdAndDeletedAtIsNull(contractId).orElseThrow().getStatus()).isEqualTo(ContractStatus.PENDING);
        assertThat(entitlementRepository.findBySourceKindAndSourceRefIdAndRevokedAtIsNull(EntitlementSourceKind.ADDON, contractId)).isEmpty();
    }
    private BillingInvoiceEntity assertProjectedInvoice() {
        var invoice = invoices.findByPspInvoiceRef(invoiceRef()).orElseThrow();
        assertThat(invoice.getContractId()).isEqualTo(contractId);
        assertThat(invoice.getBillingCustomerId()).isEqualTo(customerId);
        assertThat(invoice.getStatus()).isEqualTo("PAID");
        assertThat(invoice.getPaidAt()).isNotNull();
        assertThat(invoice.getPspSubscriptionRef()).isNull();
        assertThat(invoice.getSubtotalAmount()).isEqualTo(852L);
        assertThat(invoice.getTotalAmount()).isEqualTo(852L);
        assertThat(invoice.getTaxAmount()).isEqualTo(77L);
        assertThat(invoiceLines.findByInvoiceId(invoice.getId())).singleElement().satisfies(line -> {
            assertThat(line.getAmountIncludingTax()).isEqualTo(852L);
            assertThat(line.getTaxAmount()).isEqualTo(77L);
        });
        assertThat(events.findByEventId(paidEventId())).get()
                .satisfies(event -> assertThat(event.getProcessStatus()).isEqualTo(WebhookProcessStatus.PROCESSED));
        return invoice;
    }

    private void assertActiveOnce() throws Exception {
        var contract = billingContractRepository.findByIdAndDeletedAtIsNull(contractId).orElseThrow();
        assertThat(contract.getStatus()).isEqualTo(ContractStatus.ACTIVE);
        var nextMonth = LocalDateTime.ofInstant(next, java.time.ZoneOffset.UTC);
        assertThat(contract.getCurrentPeriodEnd()).isEqualTo(nextMonth);
        var invoiceId = assertProjectedInvoice().getId();
        assertThat(entitlementRepository.findBySourceKindAndSourceRefIdAndRevokedAtIsNull(EntitlementSourceKind.ADDON, contractId))
                .singleElement().satisfies(grant -> assertThat(grant.getValidUntil()).isEqualTo(nextMonth));

        postPaidInvoice();

        assertThat(assertProjectedInvoice().getId()).isEqualTo(invoiceId);
        assertThat(entitlementRepository.findBySourceKindAndSourceRefIdAndRevokedAtIsNull(EntitlementSourceKind.ADDON, contractId))
                .hasSize(1);
    }
}
