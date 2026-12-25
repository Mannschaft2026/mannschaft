package com.mannschaft.app.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.mail.outbox.EmailOutboxRepository;
import com.mannschaft.app.payment.connect.ConnectAccountEntity;
import com.mannschaft.app.payment.connect.ConnectAccountRepository;
import com.mannschaft.app.payment.connect.OnboardingStatus;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.entity.PaymentRequestEntity;
import com.mannschaft.app.payment.repository.PaymentRequestPaymentAttemptRepository;
import com.mannschaft.app.payment.repository.PaymentRequestRepository;
import com.mannschaft.app.payment.service.PaymentRequestApprovalService;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.PaymentApprovalValkeyFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import jakarta.persistence.EntityManager;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 正規 API と実 Security・MySQL・Valkey で、承認済み試行の再送とセッション分離を確認する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class PaymentRequestApprovalRetryRealValkeyIT extends AbstractMySqlIntegrationTest {
    private static PaymentApprovalValkeyFixture valkey;

    @BeforeAll
    static void startValkey() {
        valkey = PaymentApprovalValkeyFixture.start();
    }

    @AfterAll
    static void stopValkey() {
        if (valkey != null) valkey.close();
    }

    @Autowired MockMvc mvc;
    @Autowired EntityManager em;
    @Autowired PlatformTransactionManager tm;
    @Autowired AuthTokenService tokens;
    @Autowired ConnectAccountRepository accounts;
    @Autowired PaymentRequestRepository requests;
    @Autowired PaymentRequestPaymentAttemptRepository attempts;
    @Autowired PaymentRequestApprovalService approvals;
    @Autowired EmailOutboxRepository mail;
    @Autowired EncryptionService encryption;
    @Autowired ObjectMapper mapper;
    @MockitoBean StripePaymentProvider stripe;
    ScopeContentFixture fixture;
    UUID requestId;
    UUID payeeAccount;
    String token;
    String payeeStripeAccountId;

    @BeforeEach
    void seed() {
        valkey.installOn(redisTemplate);
        new TransactionTemplate(tm).executeWithoutResult(tx -> {
            fixture = ScopeContentFixture.create(em);
            payeeStripeAccountId = "acct_approval_retry_" + fixture.parentOrgId;
            em.createNativeQuery("UPDATE users SET email_verified_at = NOW(6) WHERE id = :id")
                    .setParameter("id", fixture.user(Actor.ADMIN)).executeUpdate();
            payeeAccount = accounts.save(ConnectAccountEntity.builder().scopeKind(ScopeKind.ORG)
                    .scopeId(fixture.parentOrgId).organizationId(fixture.parentOrgId)
                    .stripeAccountId(payeeStripeAccountId).onboardingStatus(OnboardingStatus.READY)
                    .chargesEnabled(true).payoutsEnabled(true).country("JP").defaultCurrency("JPY").build()).getId();
            requestId = requests.save(PaymentRequestEntity.builder().organizationId(fixture.parentOrgId)
                    .issuerScopeKind(ScopeKind.ORG).issuerScopeId(fixture.parentOrgId)
                    .payerScopeKind(ScopeKind.TEAM).payerScopeId(fixture.teamId).payeeConnectAccountId(payeeAccount)
                    .title("承認済み請求").faceAmount(10000).currency("JPY")
                    .dueDate(LocalDate.now().plusDays(30)).status(PaymentRequestStatus.SENT).build()).getId();
            em.flush();
        });
        token = tokens.issueAccessToken(fixture.user(Actor.ADMIN), List.of("USER"));
        when(stripe.createCustomer(anyString(), eq(fixture.user(Actor.ADMIN)))).thenReturn("cus_approval_retry");
        when(stripe.createDestinationPaymentIntent(anyLong(), anyString(), anyString(), anyLong(), anyString(),
                any(), anyString(), anyMap())).thenReturn(new StripePaymentProvider.PaymentIntentInfo(
                        "pi_approval_retry", "pi_approval_retry_secret", "requires_confirmation"));
        when(stripe.retrievePaymentIntentClientSecret("pi_approval_retry"))
                .thenReturn(new StripePaymentProvider.PaymentIntentInfo(
                        "pi_approval_retry", "pi_approval_retry_secret", "requires_confirmation"));
    }

    @AfterEach
    void cleanup() {
        if (fixture == null) return;
        new TransactionTemplate(tm).executeWithoutResult(tx -> {
            em.createNativeQuery("""
                    DELETE resume_grant FROM payment_request_resume_grants resume_grant
                    JOIN payment_request_payment_attempts attempt ON attempt.id = resume_grant.attempt_id
                    WHERE attempt.organization_id = :organization
                    """).setParameter("organization", fixture.parentOrgId).executeUpdate();
            em.createNativeQuery("DELETE FROM payment_request_payment_attempts WHERE organization_id = :organization")
                    .setParameter("organization", fixture.parentOrgId).executeUpdate();
            em.createNativeQuery("DELETE FROM escrow_transactions WHERE organization_id = :organization")
                    .setParameter("organization", fixture.parentOrgId).executeUpdate();
            em.createNativeQuery("DELETE FROM payment_requests WHERE organization_id = :organization")
                    .setParameter("organization", fixture.parentOrgId).executeUpdate();
            if (payeeAccount != null) {
                accounts.deleteById(payeeAccount);
                accounts.flush();
            }
            em.createNativeQuery("DELETE FROM stripe_customers WHERE user_id IN (:users)")
                    .setParameter("users", fixture.users.values()).executeUpdate();
            em.createNativeQuery("DELETE FROM email_outbox WHERE user_id IN (:users)")
                    .setParameter("users", fixture.users.values()).executeUpdate();
            fixture.delete(em);
        });
    }

    @Test
    void 支払請求の承認準備は書込トランザクション内で開始できない() {
        var transaction = new TransactionTemplate(tm);

        assertThatThrownBy(() -> transaction.execute(status -> approvals.prepare(
                fixture.teamId, requestId, fixture.user(Actor.ADMIN), "session")))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 本人が別トークンから再承認しても元の起票を一度だけ回復する() throws Exception {
        String path = "/api/v1/teams/" + fixture.teamId + "/payment-requests/" + requestId;
        String approval = approveByEmail(path, token);
        String payBody = mapper.writeValueAsString(java.util.Map.of("approvalId", approval));
        // 最初の応答は通信断で届かなかったものとして破棄し、同じキーで再送する。
        pay(path, token, "retry-contract", payBody).andExpect(status().isOk());
        pay(path, token, "retry-contract", payBody)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.clientSecret").value("pi_approval_retry_secret"));

        String otherToken = tokens.issueAccessToken(fixture.user(Actor.ADMIN), List.of("USER"));
        pay(path, otherToken, "retry-contract", payBody).andExpect(status().isConflict());
        String otherApproval = approveByEmail(path, otherToken);
        String resumedBody = mapper.writeValueAsString(java.util.Map.of("approvalId", otherApproval));
        pay(path, otherToken, "relogin-contract", resumedBody)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.clientSecret").value("pi_approval_retry_secret"));
        pay(path, otherToken, "relogin-contract", resumedBody)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.clientSecret").value("pi_approval_retry_secret"));

        assertThat(attempts.findAll().stream().filter(a -> requestId.equals(a.getPaymentRequestId()))).hasSize(1);
        verify(stripe, times(1)).createDestinationPaymentIntent(eq(10250L), eq("JPY"), eq("cus_approval_retry"),
                anyLong(), eq(payeeStripeAccountId), any(), anyString(), anyMap());
    }

    private String approveByEmail(String path, String token) throws Exception {
        String preparedJson = mvc.perform(post(path + "/approvals/prepare").header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.amount").value(10250))
                .andExpect(jsonPath("$.data.currency").value("JPY"))
                .andReturn().getResponse().getContentAsString();
        String approval = mapper.readTree(preparedJson).path("data").path("transactionId").asText();
        assertThat(approval).isNotBlank();
        String transaction = mapper.writeValueAsString(java.util.Map.of("transactionId", approval));
        mvc.perform(post(path + "/approvals/email/send").header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON).content(transaction))
                .andExpect(status().isOk());

        // 本試験が生成した outbox の暗号化ペイロードを正規のサービスで復号し、送信コードを取得する。
        var otpMail = mail.findAll().stream()
                .filter(row -> fixture.user(Actor.ADMIN).equals(row.getUserId()))
                .filter(row -> "MFA_EMAIL_OTP".equals(row.getTemplateKind()))
                .max(Comparator.comparing(row -> row.getCreatedAt())).orElseThrow();
        JsonNode payload = mapper.readTree(encryption.decryptBytes(otpMail.getPayloadJson()));
        assertThat(payload.path("purpose").asText()).isEqualTo("PAYMENT_APPROVAL");
        String code = payload.path("code").asText();
        String verification = mapper.writeValueAsString(java.util.Map.of("transactionId", approval, "code", code));
        mvc.perform(post(path + "/approvals/email/verify").header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON).content(verification))
                .andExpect(status().isOk());

        return approval;
    }

    private org.springframework.test.web.servlet.ResultActions pay(String path, String token, String key, String body)
            throws Exception {
        return mvc.perform(post(path + "/pay").header("Authorization", bearer(token)).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static String bearer(String value) { return "Bearer " + value; }
}
