package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mannschaft.app.billing.BillingContractEntity;
import com.mannschaft.app.billing.BillingContractRepository;
import com.mannschaft.app.billing.ContractKind;
import com.mannschaft.app.billing.ContractStatus;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.invoice.StripeWebhookPayloadFixture;
import com.stripe.model.Invoice;
import com.mannschaft.app.payment.StripeWebhookEventEntity;
import com.mannschaft.app.payment.StripeWebhookEventRepository;
import com.mannschaft.app.payment.WebhookProcessStatus;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.stripe.model.PaymentMethod;
import com.stripe.model.StripeObject;
import com.stripe.model.Subscription;
import com.stripe.model.SubscriptionSchedule;
import com.stripe.net.Webhook;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.mockito.MockedStatic;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** 本物の署名検証と MySQL で、翌月請求の先着・結び付け・再送を検証する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class BillingCheckoutFirstRenewalWebhookIT extends AbstractMySqlIntegrationTest {
    private static final ZoneId JST = ZoneId.of("Asia/Tokyo");
    private final String fixtureSuffix = UUID.randomUUID().toString().replace("-", "");
    private final String customerRef = "cus_" + fixtureSuffix;
    private final String subscriptionRef = "sub_" + fixtureSuffix;
    private final String scheduleRef = "sched_" + fixtureSuffix;
    private final String paymentMethodRef = "pm_" + fixtureSuffix;
    private final String checkoutRef = "cs_test_" + fixtureSuffix;
    private final String invoiceRef = "in_first_" + fixtureSuffix;
    private final String paidEventId = "evt_paid_" + fixtureSuffix;
    private final String priceRef = "price_" + fixtureSuffix;
    private final String taxRateRef = "txr_" + fixtureSuffix;
    private static final long INITIAL_AMOUNT = 852L;
    private static final long MONTHLY_AMOUNT = 3300L;
    private static final long MONTHLY_TAX = 300L;

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private BillingCustomerJpaRepository customers;
    @Autowired private BillingContractRepository contracts;
    @Autowired private BillingCheckoutAttemptRepository attempts;
    @Autowired private BillingInvoiceJpaRepository invoices;
    @Autowired private BillingInvoiceLineJpaRepository lines;
    @Autowired private StripeWebhookEventRepository events;
    @Autowired @Qualifier("wallClock") private Clock clock;
    @Value("${mannschaft.stripe.webhook-secret}") private String webhookSecret;

    @Test
    void 翌月請求は契約の紐付けまで確定せず同じ署名通知の再送で一度だけ投影する() throws Exception {
        verifyFirstRenewal(920_726L, false);
    }

    @Test
    void 同じテスト環境で後続請求の失敗が先着すると初回の再送は契約の延滞を解除しない() throws Exception {
        verifyFirstRenewal(920_727L, true);
    }

    private void verifyFirstRenewal(long scopeId, boolean laterPaymentFailed) throws Exception {
        ZonedDateTime start = YearMonth.now(clock.withZone(JST)).atDay(1).atStartOfDay(JST);
        ZonedDateTime end = start.plusMonths(1);
        var customer = customers.saveAndFlush(BillingCustomerEntity.builder()
                .scopeKind(EntitlementScopeKind.USER).scopeId(scopeId)
                .pspCustomerRef(customerRef).billingEmail("billing@example.test").billingName("合成請求先")
                .status("ACTIVE").provisionAttempts(0).version(0L)
                .createdAt(clock.instant()).updatedAt(clock.instant()).build());
        var contract = contracts.saveAndFlush(BillingContractEntity.builder()
                .scopeKind(EntitlementScopeKind.USER).scopeId(scopeId)
                .contractKind(ContractKind.PLAN).planKey("BASIC").status(ContractStatus.ACTIVE)
                .billingCustomerId(customer.getId()).pspCustomerRef(customerRef).stripeCheckoutSessionRef(checkoutRef)
                .contractedAt(start.minusDays(5).withZoneSameInstant(java.time.ZoneOffset.UTC).toLocalDateTime()).currentPeriodEnd(start.withZoneSameInstant(java.time.ZoneOffset.UTC).toLocalDateTime())
                .createdAt(LocalDateTime.now(clock)).updatedAt(LocalDateTime.now(clock)).version(0L).build());
        UUID quoteId = UUID.randomUUID();
        UUID approvalId = UUID.randomUUID();
        var attempt = attempts.saveAndFlush(BillingCheckoutAttemptEntity.builder()
                .quoteId(quoteId).approvalId(approvalId).contractId(contract.getId()).actorId(scopeId)
                .sessionHash("a".repeat(64)).quoteSnapshot(mapper.writeValueAsString(Map.of("scopeKind", "USER",
                        "scopeId", scopeId, "customerId", customer.getId(), "stripeTaxRate", taxRateRef,
                        "monthly", Map.of("taxName", "消費税", "taxRateBasisPoints", 1000))))
                .stripeCustomerRef(customerRef).stripePriceRef(priceRef).initialAmount(INITIAL_AMOUNT)
                .monthlyAmount(MONTHLY_AMOUNT).currency("JPY").nextStartAt(start.toInstant())
                .stripeSessionRef(checkoutRef).stripeInitialIntentRef("pi_" + fixtureSuffix)
                .stripeInitialInvoiceRef("in_initial_" + fixtureSuffix).stripePaymentMethodRef(paymentMethodRef)
                .stripeScheduleRef(scheduleRef).verifiedCheckoutEventRef("evt_checkout_" + fixtureSuffix)
                .stripeLivemode(false).status(BillingCheckoutAttemptStatus.ACTIVE)
                .createdAt(clock.instant()).updatedAt(clock.instant()).build());
        var terms = new BillingApprovedCheckoutStripeGateway.Terms(attempt.getId(), contract.getId(), quoteId,
                approvalId, "USER", scopeId, customerRef, priceRef, taxRateRef, "消費税", 1000, INITIAL_AMOUNT,
                MONTHLY_AMOUNT, "JPY", start.toInstant(), start.toInstant().minusSeconds(60), "商品", null, null);
        var metadata = BillingApprovedCheckoutStripeGateway.metadataOf(terms);
        String paid = paidEvent(metadata, start.toEpochSecond(), end.toEpochSecond());
        try (MockedStatic<Invoice> invoiceApi = mockStatic(Invoice.class);
             MockedStatic<Subscription> subscriptionApi = mockStatic(Subscription.class);
             MockedStatic<SubscriptionSchedule> scheduleApi = mockStatic(SubscriptionSchedule.class);
             MockedStatic<PaymentMethod> paymentMethodApi = mockStatic(PaymentMethod.class)) {
            Invoice official = readStripeFixture(paid, Invoice.class);
            var officialLines = spy(official.getLines());
            doReturn(officialLines.getData()).when(officialLines).autoPagingIterable();
            official.setLines(officialLines);
            invoiceApi.when(() -> Invoice.retrieve(invoiceRef)).thenReturn(official);

            assertThat(postSigned(paid)).isBetween(500, 599);
            assertThat(events.findByEventId(paidEventId)).isEmpty();
            assertThat(invoices.findByPspInvoiceRef(invoiceRef)).isEmpty();
            assertThat(contracts.findByIdAndDeletedAtIsNull(contract.getId()).orElseThrow().getCurrentPeriodEnd())
                    .isEqualTo(start.withZoneSameInstant(java.time.ZoneOffset.UTC).toLocalDateTime());

            String started = subscriptionCreated(metadata, start.toEpochSecond(), end.toEpochSecond(), subscriptionApi, scheduleApi, paymentMethodApi);
            assertThat(postSigned(started)).isEqualTo(200);
            assertThat(attempts.findById(attempt.getId()).orElseThrow().getStripeSubscriptionRef()).isEqualTo(subscriptionRef);
            assertThat(contracts.findByIdAndDeletedAtIsNull(contract.getId()).orElseThrow().getPspSubscriptionRef())
                    .isEqualTo(subscriptionRef);
            assertThat(invoices.findByPspInvoiceRef(invoiceRef)).isEmpty();

            var finalized = (ObjectNode) mapper.readTree(paid);
            String finalizedEventId = "evt_finalized_" + fixtureSuffix;
            finalized.put("id", finalizedEventId).put("type", "invoice.finalized")
                    .put("created", finalized.path("created").asLong() + 5);
            ((ObjectNode) finalized.path("data").path("object"))
                    .put("status", "open").put("amount_paid", 0).put("amount_remaining", MONTHLY_AMOUNT);
            assertThat(postSigned(mapper.writeValueAsString(finalized))).isEqualTo(200);
            assertThat(events.findByEventId(finalizedEventId).orElseThrow().getProcessStatus())
                    .isEqualTo(WebhookProcessStatus.PROCESSED);
            assertThat(invoices.findByPspInvoiceRef(invoiceRef).orElseThrow().getStatus()).isEqualTo("OPEN");

            if (laterPaymentFailed) {
                assertThat(contracts.findByIdAndDeletedAtIsNull(contract.getId()).orElseThrow().getStatus())
                        .isEqualTo(ContractStatus.ACTIVE);
                String laterInvoice = "in_later_" + fixtureSuffix;
                String laterEventId = "evt_later_fail_" + fixtureSuffix;
                var later = finalized.deepCopy();
                later.put("id", laterEventId).put("type", "invoice.payment_failed")
                        .put("created", finalized.path("created").asLong() + 1);
                var laterObject = (ObjectNode) later.path("data").path("object");
                long laterEnd = end.plusMonths(1).toEpochSecond();
                laterObject.put("id", laterInvoice).put("billing_reason", "subscription_cycle")
                        .put("period_start", end.toEpochSecond()).put("period_end", laterEnd);
                var laterLines = (ObjectNode) laterObject.path("lines");
                laterLines.put("url", "/v1/invoices/" + laterInvoice + "/lines");
                var laterLine = (ObjectNode) laterLines.path("data").get(0);
                laterLine.put("id", "il_later_" + fixtureSuffix);
                laterLine.putObject("period").put("start", end.toEpochSecond()).put("end", laterEnd);

                assertThat(postSigned(mapper.writeValueAsString(later))).isEqualTo(200);
                assertThat(invoices.findByPspInvoiceRef(laterInvoice).orElseThrow().getStatus()).isEqualTo("OPEN");
                assertThat(invoices.findLaterUnpaidRenewalRefs(contract.getId(), customer.getId(),
                        subscriptionRef, invoiceRef, end.toInstant())).containsExactly(laterInvoice);
                assertThat(events.existsByTypeAndProcessStatusAndLivemodeAndBillingContractIdAndBillingCustomerIdAndStripeObjectRefIn(
                        "invoice.payment_failed", WebhookProcessStatus.PROCESSED, false, contract.getId(),
                        customer.getId(), List.of(laterInvoice))).isTrue();
            } else {
                var failed = finalized.deepCopy();
                failed.put("id", "evt_first_fail_" + fixtureSuffix).put("type", "invoice.payment_failed")
                        .put("created", finalized.path("created").asLong() + 1);
                assertThat(postSigned(mapper.writeValueAsString(failed))).isEqualTo(200);

                // 別の未払い請求が投影済みでも、同じ環境の支払失敗の確定が無ければ初回失敗から復旧する。
                String laterInvoice = saveLaterOpenInvoice(contract.getId(), customer.getId(), scopeId, end);
                var openRefs = invoices.findLaterUnpaidRenewalRefs(contract.getId(), customer.getId(),
                        subscriptionRef, invoiceRef, end.toInstant());
                assertThat(openRefs).containsExactly(laterInvoice);
                events.saveAndFlush(StripeWebhookEventEntity.builder().eventId("evt_live_fail_" + fixtureSuffix)
                        .type("invoice.payment_failed").livemode(true).stripeObjectRef(laterInvoice)
                        .billingContractId(contract.getId()).billingCustomerId(customer.getId())
                        .processStatus(WebhookProcessStatus.PROCESSED).attemptCount(0).build());
                assertThat(events.existsByTypeAndProcessStatusAndLivemodeAndBillingContractIdAndBillingCustomerIdAndStripeObjectRefIn(
                        "invoice.payment_failed", WebhookProcessStatus.PROCESSED, true, contract.getId(), customer.getId(), openRefs))
                        .isTrue();
            }
            assertThat(contracts.findByIdAndDeletedAtIsNull(contract.getId()).orElseThrow().getStatus())
                    .isEqualTo(ContractStatus.PAST_DUE);

            assertThat(postSigned(paid)).isEqualTo(200);
            var invoice = invoices.findByPspInvoiceRef(invoiceRef).orElseThrow();
            assertThat(invoice.getContractId()).isEqualTo(contract.getId());
            assertThat(invoice.getStatus()).isEqualTo("PAID");
            assertThat(invoice.getTotalAmount()).isEqualTo(MONTHLY_AMOUNT);
            assertThat(contracts.findByIdAndDeletedAtIsNull(contract.getId()).orElseThrow().getStatus())
                    .isEqualTo(laterPaymentFailed ? ContractStatus.PAST_DUE : ContractStatus.ACTIVE);
            assertThat(contracts.findByIdAndDeletedAtIsNull(contract.getId()).orElseThrow().getCurrentPeriodEnd())
                    .isEqualTo(end.withZoneSameInstant(java.time.ZoneOffset.UTC).toLocalDateTime());
            assertThat(events.findByEventId(paidEventId).orElseThrow().getProcessStatus())
                    .isEqualTo(WebhookProcessStatus.PROCESSED);

            assertThat(postSigned(paid)).isEqualTo(200);
            assertThat(invoices.findByPspInvoiceRef(invoiceRef).orElseThrow().getId()).isEqualTo(invoice.getId());
            assertThat(lines.findByInvoiceId(invoice.getId())).hasSize(1);
            assertThat(contracts.findByIdAndDeletedAtIsNull(contract.getId()).orElseThrow().getStatus())
                    .isEqualTo(laterPaymentFailed ? ContractStatus.PAST_DUE : ContractStatus.ACTIVE);
        }
    }

    private String saveLaterOpenInvoice(UUID contractId, UUID customerId, long scopeId, ZonedDateTime nextStart) {
        String ref = "in_later_" + fixtureSuffix;
        Instant now = clock.instant();
        var invoice = invoices.saveAndFlush(BillingInvoiceEntity.builder()
                .billingCustomerId(customerId).contractId(contractId).scopeKind(EntitlementScopeKind.USER).scopeId(scopeId)
                .pspInvoiceRef(ref).pspSubscriptionRef(subscriptionRef).billingReason("subscription_cycle")
                .status("OPEN").currency("JPY").subtotalAmount(3000L).discountAmount(0L).taxAmount(300L)
                .totalAmount(3300L).issuerNameSnapshot("運営").version(0L).createdAt(now).updatedAt(now).build());
        lines.saveAndFlush(BillingInvoiceLineEntity.builder().invoiceId(invoice.getId())
                .pspLineRef("il_later_" + fixtureSuffix).stripePriceRef(priceRef).descriptionSnapshot("月額")
                .quantity(BigDecimal.ONE).amountExcludingTax(3000L).discountAmount(0L).taxAmount(300L)
                .includedInPrice(true).amountIncludingTax(3300L).periodStart(nextStart.toInstant())
                .periodEnd(nextStart.plusMonths(1).toInstant()).createdAt(now).build());
        return ref;
    }

    private int postSigned(String payload) throws Exception {
        return mvc.perform(post("/api/v1/webhooks/stripe")
                        .header("Stripe-Signature", StripeWebhookPayloadFixture.signature(payload, webhookSecret))
                        .contentType("application/json").content(payload))
                .andReturn().getResponse().getStatus();
    }

    private String paidEvent(Map<String, String> metadata, long start, long end) throws Exception {
        String line = StripeWebhookPayloadFixture.lineObject("il_first_" + fixtureSuffix, "月額", 1, MONTHLY_AMOUNT,
                0, MONTHLY_TAX, true, 1000);
        var invoice = (ObjectNode) mapper.readTree(StripeWebhookPayloadFixture.invoiceObject(
                invoiceRef, customerRef, subscriptionRef, "paid", "jpy", MONTHLY_AMOUNT, 0, MONTHLY_TAX, MONTHLY_AMOUNT, line));
        invoice.put("subtotal_excluding_tax", MONTHLY_AMOUNT - MONTHLY_TAX);
        invoice.put("billing_reason", "subscription_create").put("amount_paid", MONTHLY_AMOUNT)
                .put("amount_remaining", 0).put("period_start", start).put("period_end", start);
        invoice.putObject("subscription_details").set("metadata", mapper.valueToTree(metadata));
        var invoiceLine = (ObjectNode) invoice.path("lines").path("data").get(0);
        invoiceLine.putObject("price").put("id", priceRef);
        invoiceLine.putObject("period").put("start", start).put("end", end);
        return StripeWebhookPayloadFixture.event(paidEventId, "invoice.paid", mapper.writeValueAsString(invoice));
    }

    private String subscriptionCreated(Map<String, String> metadata, long start, long end,
                                       MockedStatic<Subscription> subscriptionApi,
                                       MockedStatic<SubscriptionSchedule> scheduleApi,
                                       MockedStatic<PaymentMethod> paymentMethodApi) throws Exception {
        String metadataJson = mapper.writeValueAsString(metadata);
        String taxJson = """
                {"id":"%s","object":"tax_rate","livemode":false,"country":"JP",
                 "display_name":"消費税","percentage":10,"inclusive":true}
                """.formatted(taxRateRef);
        String subscription = """
                {"id":"%s","object":"subscription","status":"active","livemode":false,
                 "schedule":"%s","customer":"%s","default_payment_method":"%s",
                 "current_period_start":%d,"current_period_end":%d,"metadata":%s,
                 "items":{"object":"list","has_more":false,"data":[{"object":"subscription_item",
                     "quantity":1,"price":{"id":"%s","object":"price","livemode":false,"currency":"jpy",
                     "unit_amount":%d,"tax_behavior":"inclusive","recurring":{"interval":"month","interval_count":1}},
                     "tax_rates":[%s]}]}}
                """.formatted(subscriptionRef, scheduleRef, customerRef, paymentMethodRef,
                start, end, metadataJson, priceRef, MONTHLY_AMOUNT, taxJson);
        String schedule = """
                {"id":"%s","object":"subscription_schedule","status":"active","livemode":false,
                 "subscription":"%s","customer":"%s","metadata":%s,
                 "phases":[{"start_date":%d,"end_date":%d,"default_payment_method":"%s",
                   "metadata":%s,"items":[{"price":"%s","quantity":1,"tax_rates":[%s]}]}]}
                """.formatted(scheduleRef, subscriptionRef, customerRef, metadataJson, start, end,
                paymentMethodRef, metadataJson, priceRef, taxJson);
        String paymentMethod = """
                {"id":"%s","object":"payment_method","customer":"%s","livemode":false,"type":"card"}
                """.formatted(paymentMethodRef, customerRef);
        String started = StripeWebhookPayloadFixture.event("evt_created_" + fixtureSuffix, "customer.subscription.created", subscription);
        String scheduleEvent = StripeWebhookPayloadFixture.event("evt_schedule_" + fixtureSuffix, "subscription_schedule.updated", schedule);
        String paymentMethodEvent = StripeWebhookPayloadFixture.event("evt_pm_" + fixtureSuffix, "payment_method.attached", paymentMethod);
        subscriptionApi.when(() -> Subscription.retrieve(subscriptionRef)).thenReturn(readStripeFixture(started, Subscription.class));
        scheduleApi.when(() -> SubscriptionSchedule.retrieve(scheduleRef)).thenReturn(readStripeFixture(scheduleEvent, SubscriptionSchedule.class));
        paymentMethodApi.when(() -> PaymentMethod.retrieve(paymentMethodRef)).thenReturn(readStripeFixture(paymentMethodEvent, PaymentMethod.class));
        return started;
    }

    private <T extends StripeObject> T readStripeFixture(String event, Class<T> model) throws Exception {
        String signature = StripeWebhookPayloadFixture.signature(event, webhookSecret);
        var payload = Webhook.constructEvent(event, signature, webhookSecret)
                .getDataObjectDeserializer().getObject().orElseThrow();
        return model.cast(payload);
    }
}
