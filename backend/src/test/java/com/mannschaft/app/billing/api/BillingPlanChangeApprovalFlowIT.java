package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.billing.BillingPlanChangeGateway;
import com.mannschaft.app.common.util.SessionHashUtil;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.InvoicePreviewLine;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.FutureInvoicePreview;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 実 Security・MySQL・Valkey と Stripe 境界スタブで、承認済み試行の収束を検査する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class BillingPlanChangeApprovalFlowIT extends AbstractBillingPlanChangeApiIT {
    @Autowired AuthTokenService tokens;
    @Autowired BillingPlanApprovalService approval;
    @Autowired BillingPlanContinuationApprovalService continuation;
    @Autowired PaymentApprovalStore store;
    private static GenericContainer<?> valkey;
    private static LettuceConnectionFactory connection;
    private static StringRedisTemplate actualRedis;
    private final AtomicLong amount = new AtomicLong(777L);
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
    @BeforeEach @SuppressWarnings({"unchecked", "rawtypes"}) void setup() {
        seedUpgradableContract("approval-flow");
        jwt = tokens.issueAccessToken(userId, List.of("USER"));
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
        stubStripeApply("in_plan_continuation_test", "open", true);
        var result = execute(previewId, transactionId, newKey()).andExpect(status().isAccepted()).andReturn();
        UUID changeId = UUID.fromString(body(result).path("data").path("changeId").asText());
        when(planChangeGateway.retrievePaymentAction(any(), any())).thenReturn(java.util.Optional.of(
                new BillingPlanChangeGateway.PaymentAction("payment_intent", "pi_test_secret_example", Instant.now(clock).plusSeconds(900))));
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
        actualRedis.delete(actualRedis.keys("mannschaft:payment-approval:*"));
        mockMvc.perform(get(action).header("Authorization", auth()).header("X-Payment-Approval", confirmation.toString()))
                .andExpect(status().is4xxClientError());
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
