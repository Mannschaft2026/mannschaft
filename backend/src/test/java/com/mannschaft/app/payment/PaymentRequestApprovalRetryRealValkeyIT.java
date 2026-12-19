package com.mannschaft.app.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.MannschaftApplication;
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
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import jakarta.persistence.EntityManager;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 正規 API と実 Security・MySQL・Valkey で、承認済み試行の再送とセッション分離を確認する。 */
@SpringBootTest(classes = MannschaftApplication.class, webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Testcontainers(disabledWithoutDocker = true)
class PaymentRequestApprovalRetryRealValkeyIT {
    @Container static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("mannschaft_test").withUsername("test").withPassword("test")
            .withCommand("--log-bin-trust-function-creators=1")
            .withTmpFs(java.util.Map.of("/var/lib/mysql", "rw"));
    @Container static final GenericContainer<?> VALKEY = new GenericContainer<>(
            DockerImageName.parse("valkey/valkey:8-alpine")).withExposedPorts(6379);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
        properties.add("spring.data.redis.host", VALKEY::getHost);
        properties.add("spring.data.redis.port", VALKEY::getFirstMappedPort);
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
    String token;
    String payeeStripeAccountId;

    @BeforeEach
    void seed() {
        new TransactionTemplate(tm).executeWithoutResult(tx -> {
            fixture = ScopeContentFixture.create(em);
            payeeStripeAccountId = "acct_approval_retry_" + fixture.parentOrgId;
            em.createNativeQuery("UPDATE users SET email_verified_at = NOW(6) WHERE id = :id")
                    .setParameter("id", fixture.user(Actor.ADMIN)).executeUpdate();
            UUID payee = accounts.save(ConnectAccountEntity.builder().scopeKind(ScopeKind.ORG)
                    .scopeId(fixture.parentOrgId).organizationId(fixture.parentOrgId)
                    .stripeAccountId(payeeStripeAccountId).onboardingStatus(OnboardingStatus.READY)
                    .chargesEnabled(true).payoutsEnabled(true).country("JP").defaultCurrency("JPY").build()).getId();
            requestId = requests.save(PaymentRequestEntity.builder().organizationId(fixture.parentOrgId)
                    .issuerScopeKind(ScopeKind.ORG).issuerScopeId(fixture.parentOrgId)
                    .payerScopeKind(ScopeKind.TEAM).payerScopeId(fixture.teamId).payeeConnectAccountId(payee)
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
