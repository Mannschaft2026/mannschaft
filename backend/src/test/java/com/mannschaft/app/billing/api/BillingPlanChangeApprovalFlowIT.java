package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.billing.BillingPlanChangeGateway;
import com.mannschaft.app.common.util.SessionHashUtil;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.InvoicePreviewLine;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.FutureInvoicePreview;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.PendingPlanOutcome;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.MediaType;
import org.testcontainers.containers.GenericContainer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

/** 実 Security・MySQL・Valkey と Stripe 境界スタブで、承認済み試行の収束を検査する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class BillingPlanChangeApprovalFlowIT extends AbstractBillingPlanChangeApiIT {
    @Autowired AuthTokenService tokens;
    @Autowired BillingPlanApprovalService approval;
    @Autowired BillingPlanChangeService manualChange;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.mannschaft.app.payment.stripe.StripePaymentProvider manualStripe;
    @Autowired BillingPlanContinuationApprovalService continuation;
    @Autowired PaymentApprovalStore store;
    private static GenericContainer<?> valkey;
    private static LettuceConnectionFactory connection;
    private static StringRedisTemplate actualRedis;
    private final AtomicLong amount = new AtomicLong(777L);
    private final AtomicReference<String> effectivePaymentMethod = new AtomicReference<>();
    private String jwt;

    @BeforeAll static void startValkey() {
        valkey = new GenericContainer<>("valkey/valkey:8-alpine").withExposedPorts(6379);
        valkey.start();
        connection = new LettuceConnectionFactory(valkey.getHost(), valkey.getMappedPort(6379));
        connection.afterPropertiesSet();
        connection.start();
        actualRedis = new StringRedisTemplate(connection);
        actualRedis.afterPropertiesSet();
    }
    @AfterAll static void stopValkey() {
        if (connection != null) connection.destroy();
        if (valkey != null) valkey.stop();
    }
    @BeforeEach void createJdbcOnlyCompensationTable() throws java.io.IOException {
        // test profile uses Hibernate create with Flyway disabled; the JDBC-only table has no entity.
        var resource = new org.springframework.core.io.ClassPathResource(
                "db/migration/V304.20261219223019__create_billing_plan_compensation_attempts.sql");
        String ddl = resource.getContentAsString(java.nio.charset.StandardCharsets.UTF_8)
                .replace("CREATE TABLE billing_plan_compensation_attempts", "CREATE TABLE IF NOT EXISTS billing_plan_compensation_attempts");
        jdbc.execute(ddl);
    }
    @BeforeEach @SuppressWarnings({"unchecked", "rawtypes"}) void setup() {
        seedUpgradableContract("approval-flow");
        jwt = tokens.issueAccessToken(userId, List.of("USER"));
        effectivePaymentMethod.set("pm_approved");
        when(planChangeGateway.effectivePaymentMethod(any(), any())).thenAnswer(i -> effectivePaymentMethod.get());
        when(planChangeGateway.paymentMethodDisplay(any(), any())).thenReturn(
                new com.mannschaft.app.payment.stripe.StripePaymentProvider.ApprovalCardDisplay("visa", "0042"));
        when(redisTemplate.opsForValue()).thenReturn(actualRedis.opsForValue());
        doAnswer(invocation -> {
            Object[] raw = invocation.getRawArguments();
            return actualRedis.execute((RedisScript) raw[0], (List<String>) raw[1], (Object[]) raw[2]);
        }).when(redisTemplate).execute(any(RedisScript.class), anyList(), any(Object[].class));
        when(planChangeGateway.previewPlanChange(any())).thenAnswer(invocation -> {
            BillingPlanChangeGateway.PlanChangePreviewCommand command = invocation.getArgument(0);
            Instant at = command.prorationAt() == null ? Instant.now(clock) : command.prorationAt();
            Instant start = Instant.parse("2026-12-01T00:00:00Z");
            Instant end = Instant.parse("2026-12-31T00:00:00Z");
            long value = amount.get();
            Instant renewal = billingContractRepository.findById(contractId).orElseThrow().getCurrentPeriodEnd()
                    .atZone(clock.getZone()).toInstant();
            var nextLine = new InvoicePreviewLine("jpy", 3300L, 3000L, 1L,
                    renewal.getEpochSecond(), renewal.plusSeconds(2592000).getEpochSecond(), false,
                    "subscription", TO_STRIPE_PRICE_REF, "Full");
            var next = new FutureInvoicePreview("jpy", 3300L, 3000L, 300L,
                    start.getEpochSecond(), end.getEpochSecond(), List.of(nextLine));
            return new BillingPlanChangeGateway.PlanChangeQuote("JPY", value, value - 70, 70,
                    "消費税", 1000, start, end, at,
                    List.of(new InvoicePreviewLine("jpy", value, value - 70, 1L,
                            start.getEpochSecond(), end.getEpochSecond(), true, "subscription", TO_STRIPE_PRICE_REF, "Upgrade")), next);
        });
    }
    @AfterEach void teardown() {
        transactionTemplate.executeWithoutResult(tx -> entityManager.createNativeQuery(
                "DELETE FROM billing_plan_compensation_attempts WHERE operation_id IN "
                + "(SELECT LOWER(BIN_TO_UUID(id)) FROM billing_contract_operations WHERE created_by = :actor)")
                .setParameter("actor", userId).executeUpdate());
        transactionTemplate.executeWithoutResult(tx -> entityManager.createNativeQuery(
                "DELETE FROM billing_plan_approval_attempts WHERE actor_id = :id").setParameter("id", userId).executeUpdate());
        cleanupScope();
    }
    private String auth() { return "Bearer " + jwt; }
    private UUID preview() throws Exception {
        var response = mockMvc.perform(post(String.format(PREVIEW_PATH, contractId))
                        .header("Authorization", auth()).header("Idempotency-Key", newKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"toProductKind\":\"PLAN\",\"toProductKey\":\"" + TO_PLAN_KEY + "\",\"version\":" + contractVersion() + "}"))
                .andExpect(status().isCreated()).andReturn();
        return UUID.fromString(body(response).path("data").path("previewId").asText());
    }
    private UUID approve(UUID previewId) throws Exception {
        var response = mockMvc.perform(post("/api/v1/me/billing/contracts/{id}/changes/approvals/prepare", contractId)
                        .header("Authorization", auth()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"previewId\":\"" + previewId + "\"}"))
                .andExpect(status().isOk()).andReturn();
        UUID id = UUID.fromString(body(response).path("data").path("transactionId").asText());
        String jti = tokens.parseAccessToken(jwt).getId();
        var actor = new PaymentApprovalActor(userId, SessionHashUtil.hash(jti));
        assertThat(store.verify(id.toString(), approval.resolve(actor, contractId, previewId).binding())).isTrue();
        return id;
    }
    private org.springframework.test.web.servlet.ResultActions execute(UUID previewId, UUID transactionId, String key) throws Exception {
        return mockMvc.perform(post(String.format(CHANGES_PATH, contractId)).header("Authorization", auth())
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content("{\"previewId\":\"" + previewId + "\",\"version\":" + contractVersion()
                        + ",\"transactionId\":\"" + transactionId + "\"}"));
    }
    @Test void 手動請求の承認予約と単発送信は旧契約と同じ試行を保持する() throws Exception {
        UUID previewId = preview();
        UUID approvalId = approve(previewId);
        var actor = new PaymentApprovalActor(userId, SessionHashUtil.hash(tokens.parseAccessToken(jwt).getId()));
        var request = new com.mannschaft.app.billing.api.dto.BillingPlanChangeRequest(previewId, contractVersion(), approvalId);
        when(manualStripe.prepareManualPlanInvoice(any())).thenReturn(
                new com.mannschaft.app.payment.stripe.StripePaymentProvider.PreparedManualPlanInvoice("in_manual_test_"+userId, "pi_manual_test_"+userId));
        var result = manualChange.changeWithManualInvoice(userId, contractId, request, newKey(), "{}", actor);
        assertThat(result.status()).isEqualTo(com.mannschaft.app.billing.BillingContractChangeStatus.PENDING_PAYMENT);
        var change = changesOf().get(0);
        assertThat(change.getStripeInvoiceRef()).isEqualTo("in_manual_test_"+userId);
        assertThat(change.getId()).isEqualTo(result.changeId());
        assertThat(operationRepository.findById(change.getOperationId()).orElseThrow().isManualPlanInvoice()).isTrue();
        assertThat(jdbc.queryForObject("SELECT state FROM billing_plan_compensation_attempts WHERE operation_id=?",
                String.class, change.getOperationId().toString())).isEqualTo("PAY_CALLING");
        assertThat(billingContractRepository.findById(contractId).orElseThrow().getPlanKey()).isEqualTo("BASIC");
        assertThat(approval.requireApprovedDetails(result.changeId()).paymentMethod()).isEqualTo("pm_approved");
        var terms=org.mockito.ArgumentCaptor.forClass(com.mannschaft.app.payment.stripe.StripePaymentProvider.ManualPlanInvoiceTerms.class);
        org.mockito.Mockito.verify(manualStripe,org.mockito.Mockito.times(1)).prepareManualPlanInvoice(terms.capture());
        assertThat(terms.getValue().amount()).isEqualTo(777L);
        assertThat(terms.getValue().paymentMethodRef()).isEqualTo("pm_approved");
        org.mockito.Mockito.verify(manualStripe,org.mockito.Mockito.times(1)).payManualPlanInvoice(any(),any());
        org.mockito.Mockito.verify(planChangeGateway,org.mockito.Mockito.never()).applyPlanChange(any());
        assertThatThrownBy(() -> manualChange.changeWithManualInvoice(userId, contractId, request, newKey(), "{}", actor))
                .isInstanceOf(RuntimeException.class);
        org.mockito.Mockito.verify(manualStripe,org.mockito.Mockito.times(1)).prepareManualPlanInvoice(any());
        org.mockito.Mockito.verify(manualStripe,org.mockito.Mockito.times(1)).payManualPlanInvoice(any(),any());
    }
    @Test void 指定カードの請求経路が未完成なら承認済みでもStripe更新を実行しない() throws Exception {
        UUID previewId = preview();
        UUID transactionId = approve(previewId);
        execute(previewId, transactionId, newKey()).andExpect(status().is5xxServerError());
        assertThat(planChangeCalls("applyPlanChange")).isZero();
        assertThat(changesOf()).isEmpty();
    }
    @Test void 同額でも承認後に支払手段が変われば変更を起票しない() throws Exception {
        UUID previewId = preview();
        UUID transactionId = approve(previewId);
        effectivePaymentMethod.set("pm_changed");
        execute(previewId, transactionId, newKey()).andExpect(status().is4xxClientError());
        assertThat(planChangeCalls("applyPlanChange")).isZero();
        assertThat(changesOf()).isEmpty();
    }
    @Test void 承認済み同一試行の再送は同じ結果に収束する() throws Exception {
        UUID previewId = preview();
        UUID transactionId = approve(previewId);
        String key = newKey();
        execute(previewId, transactionId, key).andExpect(status().isAccepted());
        execute(previewId, transactionId, key).andExpect(status().isAccepted());
        assertThat(planChangeCalls("applyPlanChange")).isEqualTo(1L);
        assertThat(changesOf()).hasSize(1);
    }
    @Test void 別トークンは同じ請求の再確認後だけ既存3DSを再取得できる() throws Exception {
        UUID previewId = preview();
        UUID transactionId = approve(previewId);
        when(planChangeGateway.applyPlanChange(any())).thenReturn(new BillingPlanChangeGateway.PlanChangeApplyResult(
                "in_plan_continuation_test", "open", true, Instant.now(clock).plusSeconds(3600).truncatedTo(java.time.temporal.ChronoUnit.SECONDS),
                "{\"items\":[]}", null));
        var result = execute(previewId, transactionId, newKey()).andExpect(status().isAccepted()).andReturn();
        UUID changeId = UUID.fromString(body(result).path("data").path("changeId").asText());
        var storedChange = changesOf().get(0);
        Instant start = Instant.parse("2026-12-01T00:00:00Z");
        Instant end = Instant.parse("2026-12-31T00:00:00Z");
        var line = new InvoicePreviewLine("jpy", 777L, 707L, 1L, start.getEpochSecond(), end.getEpochSecond(),
                true, "subscription", TO_STRIPE_PRICE_REF, "Upgrade");
        var outcome = new PendingPlanOutcome(subscriptionRef, "cus_pr6b1_" + userId, "in_plan_continuation_test",
                "cus_pr6b1_" + userId, subscriptionRef, storedChange.getOperationId().toString(), "open",
                "subscription_update", "requires_action", 777L, "jpy", storedChange.getPendingUpdateExpiresAt().getEpochSecond(),
                TO_STRIPE_PRICE_REF, 1L, List.of(line), true, 777L, "jpy");
        when(planChangeGateway.inspectPendingPlanChange(subscriptionRef)).thenReturn(java.util.Optional.of(outcome));
        when(planChangeGateway.retrievePaymentAction(any(), any())).thenReturn(java.util.Optional.of(
                new BillingPlanChangeGateway.PaymentAction("payment_intent", "pi_test_secret_example", Instant.now(clock).plusSeconds(900),
                        outcome.amountDue(), outcome.currency(), outcome.amountDue(), outcome.currency(), outcome.invoiceCustomerRef(),
                        outcome.invoiceSubscriptionRef(), outcome.invoiceRef(), outcome.operationRef(), outcome.invoiceLines(), "pi_plan", "pm_approved")));
        jwt = tokens.issueAccessToken(userId, List.of("USER"));
        String action = "/api/v1/me/billing/contracts/" + contractId + "/changes/" + changeId + "/payment-action";
        mockMvc.perform(get(action).header("Authorization", auth())).andExpect(status().is4xxClientError());
        var prepared = mockMvc.perform(post(action + "/approvals/prepare").header("Authorization", auth()))
                .andExpect(status().isOk()).andReturn();
        UUID confirmation = UUID.fromString(body(prepared).path("data").path("transactionId").asText());
        var actor = new PaymentApprovalActor(userId, SessionHashUtil.hash(tokens.parseAccessToken(jwt).getId()));
        assertThat(store.verify(confirmation.toString(), continuation.resolve(actor, contractId, changeId).binding())).isTrue();
        mockMvc.perform(get(action).header("Authorization", auth()).header("X-Payment-Approval", confirmation.toString()))
                .andExpect(status().isOk());
        mockMvc.perform(get(action).header("Authorization", auth()).header("X-Payment-Approval", confirmation.toString()))
                .andExpect(status().isOk());
        assertThat(planChangeCalls("applyPlanChange")).isEqualTo(1L);
        // 同じ invoice・同額でも別の PaymentIntent / カードは返さない。
        when(planChangeGateway.retrievePaymentAction(any(), any())).thenReturn(java.util.Optional.of(
                new BillingPlanChangeGateway.PaymentAction("payment_intent", "pi_other_secret_example", Instant.now(clock).plusSeconds(900),
                        outcome.amountDue(), outcome.currency(), outcome.amountDue(), outcome.currency(), outcome.invoiceCustomerRef(),
                        outcome.invoiceSubscriptionRef(), outcome.invoiceRef(), outcome.operationRef(), outcome.invoiceLines(), "pi_other", "pm_approved")));
        mockMvc.perform(get(action).header("Authorization", auth()).header("X-Payment-Approval", confirmation.toString()))
                .andExpect(status().is4xxClientError()).andExpect(jsonPath("$.data.paymentAction.clientSecret").doesNotExist());
        when(planChangeGateway.retrievePaymentAction(any(), any())).thenReturn(java.util.Optional.of(
                new BillingPlanChangeGateway.PaymentAction("payment_intent", "pi_test_secret_example", Instant.now(clock).plusSeconds(900),
                        outcome.amountDue(), outcome.currency(), outcome.amountDue(), outcome.currency(), outcome.invoiceCustomerRef(),
                        outcome.invoiceSubscriptionRef(), outcome.invoiceRef(), outcome.operationRef(), outcome.invoiceLines(), "pi_plan", "pm_other")));
        mockMvc.perform(get(action).header("Authorization", auth()).header("X-Payment-Approval", confirmation.toString()))
                .andExpect(status().is4xxClientError()).andExpect(jsonPath("$.data.paymentAction.clientSecret").doesNotExist());
        // Stripe側PaymentIntentが承認額と食い違う場合、clientSecretは返さない。
        when(planChangeGateway.retrievePaymentAction(any(), any())).thenReturn(java.util.Optional.of(
                new BillingPlanChangeGateway.PaymentAction("payment_intent", "pi_test_secret_example", Instant.now(clock).plusSeconds(900),
                        778L, outcome.currency(), outcome.amountDue(), outcome.currency(), outcome.invoiceCustomerRef(),
                        outcome.invoiceSubscriptionRef(), outcome.invoiceRef(), outcome.operationRef(), outcome.invoiceLines(), "pi_plan", "pm_approved")));
        mockMvc.perform(get(action).header("Authorization", auth()).header("X-Payment-Approval", confirmation.toString()))
                .andExpect(status().is4xxClientError()).andExpect(jsonPath("$.data.paymentAction.clientSecret").doesNotExist());
        actualRedis.delete(actualRedis.keys("mannschaft:payment-approval:*"));
        mockMvc.perform(get(action).header("Authorization", auth()).header("X-Payment-Approval", confirmation.toString()))
                .andExpect(status().is4xxClientError());
        assertThat(planChangeCalls("applyPlanChange")).isEqualTo(1L);
    }
    @Test void 応答喪失後は同一operationと請求明細を照合して3DSを回収する() throws Exception {
        UUID previewId = preview();
        UUID transactionId = approve(previewId);
        when(planChangeGateway.applyPlanChange(any())).thenThrow(new RuntimeException("simulated timeout"));
        execute(previewId, transactionId, newKey()).andExpect(status().is5xxServerError());
        var change = changesOf().get(0);
        long expires = Instant.now(clock).plusSeconds(3600).getEpochSecond();
        Instant start = Instant.parse("2026-12-01T00:00:00Z");
        Instant end = Instant.parse("2026-12-31T00:00:00Z");
        var line = new InvoicePreviewLine("jpy", 777L, 707L, 1L, start.getEpochSecond(), end.getEpochSecond(),
                true, "subscription", TO_STRIPE_PRICE_REF, "Upgrade");
        var outcome = new PendingPlanOutcome(subscriptionRef, "cus_pr6b1_" + userId, "in_recovered",
                "cus_pr6b1_" + userId, subscriptionRef, change.getOperationId().toString(), "open",
                "subscription_update", "requires_action", 777L, "jpy", expires, TO_STRIPE_PRICE_REF, 1L, List.of(line), true, 777L, "jpy");
        when(planChangeGateway.inspectPendingPlanChange(subscriptionRef)).thenReturn(java.util.Optional.of(outcome));
        when(planChangeGateway.retrievePaymentAction(any(), any())).thenReturn(java.util.Optional.of(
                new BillingPlanChangeGateway.PaymentAction("payment_intent", "pi_test_secret_example", Instant.now(clock).plusSeconds(900),
                        outcome.amountDue(), outcome.currency(), outcome.amountDue(), outcome.currency(), outcome.invoiceCustomerRef(),
                        outcome.invoiceSubscriptionRef(), outcome.invoiceRef(), outcome.operationRef(), outcome.invoiceLines(), "pi_plan", "pm_approved")));
        String action = "/api/v1/me/billing/contracts/" + contractId + "/changes/" + change.getId() + "/payment-action";
        mockMvc.perform(post(action + "/recovery").header("Authorization", auth()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").value("ACTION_REQUIRED"));
        mockMvc.perform(get(action).header("Authorization", auth())).andExpect(status().isOk());
        assertThat(planChangeCalls("applyPlanChange")).isEqualTo(1L);
        assertThat(changesOf()).hasSize(1);
    }

    @Test void 応答喪失後の支払済みinvoiceを同じoperationへ束縛し署名付き通知を待つ() throws Exception {
        UUID previewId = preview();
        UUID transactionId = approve(previewId);
        when(planChangeGateway.applyPlanChange(any())).thenThrow(new RuntimeException("simulated timeout"));
        execute(previewId, transactionId, newKey()).andExpect(status().is5xxServerError());
        var change = changesOf().get(0);
        Instant start = Instant.parse("2026-12-01T00:00:00Z");
        Instant end = Instant.parse("2026-12-31T00:00:00Z");
        var line = new InvoicePreviewLine("jpy", 777L, 707L, 1L, start.getEpochSecond(), end.getEpochSecond(),
                true, "subscription", TO_STRIPE_PRICE_REF, "Upgrade");
        var paid = new PendingPlanOutcome(subscriptionRef, "cus_pr6b1_" + userId, "in_paid_recovery",
                "cus_pr6b1_" + userId, subscriptionRef, change.getOperationId().toString(), "paid",
                "subscription_update", "succeeded", 777L, "jpy", null, TO_STRIPE_PRICE_REF, 1L, List.of(line), false, 777L, "jpy");
        when(planChangeGateway.inspectPendingPlanChange(subscriptionRef)).thenReturn(java.util.Optional.of(paid));
        String action = "/api/v1/me/billing/contracts/" + contractId + "/changes/" + change.getId() + "/payment-action";
        mockMvc.perform(post(action + "/recovery").header("Authorization", auth()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").value("AWAITING_WEBHOOK"));
        mockMvc.perform(post(action + "/recovery").header("Authorization", auth()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").value("AWAITING_WEBHOOK"));
        assertThat(changesOf()).hasSize(1);
        assertThat(changesOf().get(0).getStatus()).isEqualTo(com.mannschaft.app.billing.BillingContractChangeStatus.PENDING_PAYMENT);
        assertThat(changesOf().get(0).getStripeInvoiceRef()).isEqualTo("in_paid_recovery");
        assertThat(billingContractRepository.findById(contractId).orElseThrow().getPlanKey()).isEqualTo(FROM_PLAN_KEY);
        assertThat(planChangeCalls("applyPlanChange")).isEqualTo(1L);
    }

    @Test void 応答喪失後の別operationは回収しない() throws Exception {
        UUID previewId = preview();
        UUID transactionId = approve(previewId);
        when(planChangeGateway.applyPlanChange(any())).thenThrow(new RuntimeException("simulated timeout"));
        execute(previewId, transactionId, newKey()).andExpect(status().is5xxServerError());
        var change = changesOf().get(0);
        var wrong = new PendingPlanOutcome(subscriptionRef, "cus_pr6b1_" + userId, "in_wrong",
                "cus_pr6b1_" + userId, subscriptionRef, UUID.randomUUID().toString(), "open", "subscription_update",
                "requires_action", 777L, "jpy", Instant.now(clock).plusSeconds(3600).getEpochSecond(),
                TO_STRIPE_PRICE_REF, 1L, List.of(), true, 777L, "jpy");
        when(planChangeGateway.inspectPendingPlanChange(subscriptionRef)).thenReturn(java.util.Optional.of(wrong));
        String action = "/api/v1/me/billing/contracts/" + contractId + "/changes/" + change.getId() + "/payment-action";
        mockMvc.perform(post(action + "/recovery").header("Authorization", auth()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").value("UNRESOLVED"));
        mockMvc.perform(get(action).header("Authorization", auth())).andExpect(status().is4xxClientError());
        assertThat(planChangeCalls("applyPlanChange")).isEqualTo(1L);
    }

    @Test void Stripe再見積りが変われば予約も起票もしない() throws Exception {
        UUID previewId = preview();
        UUID transactionId = approve(previewId);
        amount.set(778L);
        execute(previewId, transactionId, newKey()).andExpect(status().is4xxClientError());
        assertThat(planChangeCalls("applyPlanChange")).isZero();
        assertThat(changesOf()).isEmpty();
    }
}
