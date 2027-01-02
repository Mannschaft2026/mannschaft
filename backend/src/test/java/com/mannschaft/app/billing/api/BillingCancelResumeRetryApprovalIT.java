package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.billing.ActiveBillingContractOperationPointerRepository;
import com.mannschaft.app.billing.BillingContractOperationRepository;
import com.mannschaft.app.billing.BillingOperationStatus;
import com.mannschaft.app.billing.ContractStatus;
import com.mannschaft.app.billing.api.dto.BillingResumeRequest;
import com.mannschaft.app.billing.invoice.StripeWebhookPayloadFixture;
import com.mannschaft.app.common.util.SessionHashUtil;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.BillingResumeEvidence;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.CancelResumeLine;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.CancelResumeQuote;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Stripe の結果が不明な撤回を、別操作として再実行しない。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class BillingCancelResumeRetryApprovalIT extends AbstractBillingCancelResumeApiIT {
    private static final String SUB = "sub_resume_retry_test";
    @Autowired AuthTokenService tokens;
    @Autowired ActiveBillingContractOperationPointerRepository pointers;
    @Autowired BillingContractOperationRepository operations;
    @Autowired BillingCancelResumeApprovalService approval;
    @Autowired PaymentApprovalStore approvalStore;
    @Value("${mannschaft.stripe.webhook-secret}") private String webhookSecret;
    private long userId;
    private UUID contractId;
    private String token;
    private LocalDateTime end;
    private PaymentApprovalValkeyFixture valkey;

    @BeforeEach void setUp() {
        userId = insertUser("resume-retry");
        end = LocalDateTime.now(clock).plusDays(20).withNano(0);
        contractId = insertContract(userId, ContractStatus.ACTIVE, PRICE_JPY, SUB, end, LocalDateTime.now(clock).minusDays(1));
        stubStripeSubscription(SUB, true, end);
        token = tokens.issueAccessToken(userId, List.of("USER"));
        valkey = new PaymentApprovalValkeyFixture(redisTemplate);
        String customer = reloadContract(contractId).getPspCustomerRef();
        long nextStart = end.atZone(clock.getZone()).toEpochSecond();
        long nextEnd = end.plusMonths(1).atZone(clock.getZone()).toEpochSecond();
        var line = new CancelResumeLine("jpy", 1_200L, 1_091L, 1L, nextStart, nextEnd,
                false, "price_resume_retry_test", "月会費");
        when(billingPaymentGateway.previewCancelResume(SUB, customer)).thenReturn(new CancelResumeQuote(
                SUB, customer, "pm_resume_retry_test", "visa", "4242", "jpy", 1_200L, 1_091L, 109L,
                nextStart, nextEnd, List.of(line)));
    }
    @AfterEach void tearDown() { cleanupScope(userId); }

    @Test void 結果不明の同一試行の再送では新しいStripe変更を作らない() throws Exception {
        when(billingPaymentGateway.revertCancelAtPeriodEnd(eq(SUB), any(UUID.class)))
                .thenThrow(new IllegalStateException("transport outcome unknown"));
        String key = UUID.randomUUID().toString();
        var approved = approvedRequest(key);
        String body = objectMapper.writeValueAsString(approved);
        mockMvc.perform(delete(String.format(CANCEL_PATH, contractId)).header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadGateway());
        long calls = stripeCallsFor("revertCancelAtPeriodEnd", SUB);
        assertThat(calls).as("初回は実際にStripe変更を試みる").isEqualTo(1);
        assertThat(pointers.findById(contractId)).as("結果不明の間は既存予約を保持する").isPresent();
        var pointer = pointers.findById(contractId).orElseThrow();
        var operation = operations.findByIdAndDeletedAtIsNull(pointer.getOperationId()).orElseThrow();
        assertThat(operation.getRequestHash()).as("承認・署名済みセッション・同一試行を予約へ束縛する")
                .isNotEqualTo("0".repeat(64)).isNotBlank();
        String otherToken = tokens.issueAccessToken(userId, List.of("USER"));
        mockMvc.perform(delete(String.format(CANCEL_PATH, contractId)).header("Authorization", "Bearer " + otherToken)
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().is4xxClientError());
        String otherBody = objectMapper.writeValueAsString(
                new BillingResumeRequest(approved.version(), UUID.randomUUID(), approved.approvalContext()));
        mockMvc.perform(delete(String.format(CANCEL_PATH, contractId)).header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(otherBody))
                .andExpect(status().is4xxClientError());
        assertThat(stripeCallsFor("revertCancelAtPeriodEnd", SUB)).isEqualTo(calls);
    }
    @Test void 同じ承認の再送では証拠が一致した場合だけ契約に反映する() throws Exception {
        when(billingPaymentGateway.revertCancelAtPeriodEnd(eq(SUB), any(UUID.class)))
                .thenThrow(new IllegalStateException("response lost"));
        String key = newKey();
        var approved = approvedRequest(key);
        String body = objectMapper.writeValueAsString(approved);
        var request = delete(String.format(CANCEL_PATH, contractId)).header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body);

        mockMvc.perform(request).andExpect(status().isBadGateway());
        UUID operationId = pointers.findById(contractId).orElseThrow().getOperationId();
        String customer = reloadContract(contractId).getPspCustomerRef();
        long periodEnd = end.atZone(clock.getZone()).toEpochSecond();
        when(billingPaymentGateway.readResumeEvidence(SUB, customer, operationId))
                .thenReturn(Optional.of(new BillingResumeEvidence(SUB, customer, UUID.randomUUID(), periodEnd)),
                        Optional.of(new BillingResumeEvidence(SUB, customer, operationId, periodEnd)));

        mockMvc.perform(request).andExpect(status().isConflict());
        assertThat(reloadContract(contractId).getCancelledAt()).isNotNull();
        assertThat(pointers.findById(contractId)).isPresent();

        var recovered = mockMvc.perform(request).andExpect(status().isOk()).andReturn();
        assertThat(reloadContract(contractId).getCancelledAt()).isNull();
        assertThat(pointers.findById(contractId)).isEmpty();
        assertThat(operations.findByIdAndDeletedAtIsNull(operationId).orElseThrow().getStatus())
                .isEqualTo(BillingOperationStatus.APPLIED);
        cancel(userId, contractId, reloadContract(contractId).getVersion(), newKey()).andExpect(status().isOk());
        assertThat(reloadContract(contractId).getCancelledAt()).isNotNull();
        var replayed = mockMvc.perform(request).andExpect(status().isOk()).andReturn();
        assertThat(body(replayed)).isEqualTo(body(recovered));
        assertThat(stripeCallsFor("revertCancelAtPeriodEnd", SUB)).isEqualTo(1);
        assertThat(stripeCallsFor("readResumeEvidence", SUB)).isEqualTo(2);
    }

    @Test void 署名済みWebhookは元の撤回とStripeの証拠が一致するときだけ確定する() throws Exception {
        when(billingPaymentGateway.revertCancelAtPeriodEnd(eq(SUB), any(UUID.class)))
                .thenThrow(new IllegalStateException("response lost"));
        String key = newKey();
        var request = delete(String.format(CANCEL_PATH, contractId)).header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(approvedRequest(key)));
        mockMvc.perform(request).andExpect(status().isBadGateway());

        UUID operationId = pointers.findById(contractId).orElseThrow().getOperationId();
        String customer = reloadContract(contractId).getPspCustomerRef();
        long periodEnd = end.atZone(clock.getZone()).toEpochSecond();
        int approvalAccesses = valkey.accesses();
        long quoteCalls = stripeCalls("previewCancelResume");
        assertThat(approvalAccesses).isPositive();
        assertThat(quoteCalls).isPositive();
        when(billingPaymentGateway.readResumeEvidence(SUB, customer, operationId))
                .thenReturn(Optional.of(new BillingResumeEvidence(SUB, customer, operationId, periodEnd + 1)),
                        Optional.of(new BillingResumeEvidence(SUB, customer, operationId, periodEnd)));

        postSubscriptionUpdated(UUID.randomUUID(), customer, periodEnd).andExpect(status().isOk());
        postSubscriptionUpdated(operationId, "cus_other", periodEnd).andExpect(status().is5xxServerError());
        assertThat(stripeCallsFor("readResumeEvidence", SUB)).isZero();
        postSubscriptionUpdated(operationId, customer, periodEnd).andExpect(status().isOk());
        assertThat(reloadContract(contractId).getCancelledAt()).isNotNull();
        assertThat(pointers.findById(contractId)).isPresent();

        postSubscriptionUpdated(operationId, customer, periodEnd).andExpect(status().isOk());
        postSubscriptionUpdated(operationId, customer, periodEnd).andExpect(status().isOk());
        var recovered = reloadContract(contractId);
        assertThat(recovered.getCancelledAt()).isNull();
        assertThat(recovered.getCurrentPeriodEnd()).isEqualTo(end);
        assertThat(recovered.getVersion()).isEqualTo(1L);
        assertThat(pointers.findById(contractId)).isEmpty();
        assertThat(operations.findByIdAndDeletedAtIsNull(operationId).orElseThrow().getStatus())
                .isEqualTo(BillingOperationStatus.APPLIED);
        assertThat(stripeCallsFor("revertCancelAtPeriodEnd", SUB)).isEqualTo(1);
        assertThat(stripeCallsFor("readResumeEvidence", SUB)).isEqualTo(2);
        assertThat(valkey.accesses()).as("Webhookは利用者の取引承認を読み書きしない").isEqualTo(approvalAccesses);
        assertThat(stripeCalls("previewCancelResume"))
                .as("Webhookは利用者向けの承認見積りを作らない").isEqualTo(quoteCalls);
    }

    private BillingResumeRequest approvedRequest(String key) {
        String tokenId = tokens.parseAccessToken(token).getId();
        var actor = new PaymentApprovalActor(userId, SessionHashUtil.hash(tokenId));
        var prepared = approval.prepare(actor, contractId, 0L, key);
        var binding = approval.resolve(actor, contractId, 0L, key).binding();
        assertThat(approvalStore.verify(prepared.transactionId().toString(), binding)).isTrue();
        return new BillingResumeRequest(prepared.version(), prepared.transactionId(), prepared.approvalContext());
    }

    private ResultActions postSubscriptionUpdated(UUID operationId, String customer, long periodEnd) throws Exception {
        String object = """
                {"id":"%s","object":"subscription","customer":"%s","status":"active",
                 "cancel_at_period_end":false,"current_period_end":%d,"metadata":{"billingOperationId":"%s"}}
                """.formatted(SUB, customer, periodEnd, operationId);
        String payload = StripeWebhookPayloadFixture.event("evt_resume_recovery_" + UUID.randomUUID(),
                "customer.subscription.updated", object);
        return mockMvc.perform(post("/api/v1/webhooks/stripe")
                        .header("Stripe-Signature", StripeWebhookPayloadFixture.signature(payload, webhookSecret))
                        .contentType(MediaType.APPLICATION_JSON).content(payload));
    }

}
