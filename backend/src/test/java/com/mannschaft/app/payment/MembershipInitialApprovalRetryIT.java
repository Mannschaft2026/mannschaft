package com.mannschaft.app.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.MannschaftApplication;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.mail.outbox.EmailOutboxRepository;
import com.mannschaft.app.payment.connect.ConnectAccountEntity;
import com.mannschaft.app.payment.connect.ConnectAccountRepository;
import com.mannschaft.app.payment.connect.OnboardingStatus;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.payment.entity.StripeCustomerEntity;
import com.mannschaft.app.payment.repository.PaymentItemRepository;
import com.mannschaft.app.payment.repository.StripeCustomerRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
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

/** 実 Security・MySQL・Valkey と Stripe 境界スタブで、加入の同一意図による障害回復を検証する。 */
@SpringBootTest(classes = MannschaftApplication.class, webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Testcontainers(disabledWithoutDocker = true)
class MembershipInitialApprovalRetryIT {
    @Container static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("mannschaft_test").withUsername("test").withPassword("test")
            .withCommand("--log-bin-trust-function-creators=1").withTmpFs(Map.of("/var/lib/mysql", "rw"));
    @Container static final GenericContainer<?> VALKEY = new GenericContainer<>(DockerImageName.parse("valkey/valkey:8-alpine"))
            .withExposedPorts(6379);
    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url", MYSQL::getJdbcUrl); p.add("spring.datasource.username", MYSQL::getUsername);
        p.add("spring.datasource.password", MYSQL::getPassword); p.add("spring.data.redis.host", VALKEY::getHost);
        p.add("spring.data.redis.port", VALKEY::getFirstMappedPort);
    }
    @Autowired MockMvc mvc; @Autowired EntityManager em; @Autowired PlatformTransactionManager tm;
    @Autowired AuthTokenService tokens; @Autowired ConnectAccountRepository accounts;
    @Autowired StripeCustomerRepository customers; @Autowired PaymentItemRepository items;
    @Autowired EmailOutboxRepository mail; @Autowired EncryptionService encryption; @Autowired ObjectMapper mapper;
    @MockitoBean StripePaymentProvider stripe;
    ScopeContentFixture fixture; long itemId; String token;

    @BeforeEach void seed() {
        new TransactionTemplate(tm).executeWithoutResult(tx -> {
            fixture = ScopeContentFixture.create(em);
            long user = fixture.user(Actor.ADMIN);
            em.createNativeQuery("UPDATE users SET email_verified_at = NOW(6) WHERE id = :id").setParameter("id", user).executeUpdate();
            customers.save(StripeCustomerEntity.builder().userId(user).stripeCustomerId("cus_initial_retry")
                    .defaultPaymentMethod("pm_initial_retry").build());
            accounts.save(ConnectAccountEntity.builder().scopeKind(ScopeKind.TEAM).scopeId(fixture.teamId)
                    .organizationId(fixture.parentOrgId).stripeAccountId("acct_initial_retry")
                    .onboardingStatus(OnboardingStatus.READY).chargesEnabled(true).payoutsEnabled(true).build());
            itemId = items.save(PaymentItemEntity.builder().teamId(fixture.teamId).organizationId(fixture.parentOrgId)
                    .name("月会費").type(PaymentItemType.MONTHLY_FEE).amount(BigDecimal.valueOf(3000)).currency("JPY")
                    .isRecurring(true).billingInterval(BillingInterval.MONTHLY).build()).getId();
            em.flush();
        });
        token = tokens.issueAccessToken(fixture.user(Actor.ADMIN), List.of("USER"));
        var pi = new StripePaymentProvider.PaymentIntentInfo("pi_initial_retry", "pi_initial_retry_secret", "succeeded");
        when(stripe.createAndConfirmDestinationPaymentIntent(anyLong(), eq("JPY"), eq("cus_initial_retry"),
                anyLong(), eq("acct_initial_retry"), any(), eq("pm_initial_retry"), anyString())).thenReturn(pi);
        when(stripe.retrievePaymentIntentClientSecret("pi_initial_retry")).thenReturn(pi);
        when(stripe.createProduct(anyString(), eq(itemId), anyString())).thenReturn("prod_initial_retry");
        when(stripe.createRecurringPrice(anyString(), any(), eq("JPY"), eq(BillingInterval.MONTHLY), anyString()))
                .thenAnswer(call -> call.<String>getArgument(4).contains("surcharge") ? "price_fee_retry" : "price_initial_retry");
        when(stripe.createSubscription(anyString(), anyList(), anyString(), anyString(), any(), anyLong(), anyString()))
                .thenThrow(new BusinessException(PaymentErrorCode.STRIPE_API_ERROR))
                .thenReturn(new StripePaymentProvider.SubscriptionInfo("sub_initial_retry", "active", 2000000000L));
    }

    @Test void 外部応答失敗後も同じ承認の初回請求と継続加入を一件に回収する() throws Exception {
        String path = "/api/v1/payment-items/" + itemId + "/subscribe";
        long user = fixture.user(Actor.ADMIN);
        String payload = mapper.writeValueAsString(Map.of("beneficiaryUserId", user));
        String result = mvc.perform(post(path + "/approvals/prepare").header("Authorization", bearer(token))
                .contentType(MediaType.APPLICATION_JSON).content(payload)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String approval = mapper.readTree(result).path("data").path("transactionId").asText();
        String challenge = mapper.writeValueAsString(Map.of("beneficiaryUserId", user, "transactionId", approval));
        mvc.perform(post(path + "/approvals/email/send").header("Authorization", bearer(token))
                .contentType(MediaType.APPLICATION_JSON).content(challenge)).andExpect(status().isOk());
        var row = mail.findAll().stream().filter(m -> user == m.getUserId())
                .filter(m -> "MFA_EMAIL_OTP".equals(m.getTemplateKind())).max(Comparator.comparing(m -> m.getCreatedAt())).orElseThrow();
        String code = mapper.readTree(encryption.decryptBytes(row.getPayloadJson())).path("code").asText();
        String verify = mapper.writeValueAsString(Map.of("beneficiaryUserId", user, "transactionId", approval, "code", code));
        mvc.perform(post(path + "/approvals/email/verify").header("Authorization", bearer(token))
                .contentType(MediaType.APPLICATION_JSON).content(verify)).andExpect(status().isOk());
        mvc.perform(post(path).header("Authorization", bearer(token)).contentType(MediaType.APPLICATION_JSON).content(challenge))
                .andExpect(status().is5xxServerError());
        mvc.perform(post(path).header("Authorization", bearer(token)).contentType(MediaType.APPLICATION_JSON).content(challenge))
                .andExpect(status().isCreated());
        mvc.perform(post(path).header("Authorization", bearer(token)).contentType(MediaType.APPLICATION_JSON).content(challenge))
                .andExpect(status().isCreated());
        String otherToken = tokens.issueAccessToken(user, List.of("USER"));
        mvc.perform(post(path).header("Authorization", bearer(otherToken)).contentType(MediaType.APPLICATION_JSON).content(challenge))
                .andExpect(status().isConflict());
        verify(stripe, times(1)).createAndConfirmDestinationPaymentIntent(anyLong(), eq("JPY"), eq("cus_initial_retry"),
                anyLong(), eq("acct_initial_retry"), any(), eq("pm_initial_retry"), anyString());
        Long count = new TransactionTemplate(tm).execute(tx -> ((Number) em.createNativeQuery(
                "SELECT count(*) FROM membership_subscriptions WHERE payment_item_id = :id").setParameter("id", itemId).getSingleResult()).longValue());
        assertThat(count).isEqualTo(1L);
    }
    private String bearer(String value) { return "Bearer " + value; }
}
