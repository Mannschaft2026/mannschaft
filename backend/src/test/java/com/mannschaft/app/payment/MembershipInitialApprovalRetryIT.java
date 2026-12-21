package com.mannschaft.app.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.LockDataPageResidency;
import com.mannschaft.app.support.test.PaymentApprovalValkeyFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 実 Security・MySQL・Valkey と Stripe 境界スタブで、加入の同一意図による障害回復を検証する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class MembershipInitialApprovalRetryIT extends AbstractMySqlIntegrationTest {
    private static PaymentApprovalValkeyFixture valkey;

    @BeforeAll
    static void startValkey() {
        valkey = PaymentApprovalValkeyFixture.start();
    }

    @AfterAll
    static void stopValkey() {
        if (valkey != null) valkey.close();
    }

    @Autowired MockMvc mvc; @Autowired EntityManager em; @Autowired PlatformTransactionManager tm;
    @Autowired AuthTokenService tokens; @Autowired ConnectAccountRepository accounts;
    @Autowired StripeCustomerRepository customers; @Autowired PaymentItemRepository items;
    @Autowired EmailOutboxRepository mail; @Autowired EncryptionService encryption; @Autowired ObjectMapper mapper;
    @MockitoBean StripePaymentProvider stripe;
    ScopeContentFixture fixture; long itemId; String token; String customer; String paymentMethod; String account;

    @BeforeEach void seed() {
        valkey.installOn(redisTemplate);
        new TransactionTemplate(tm).executeWithoutResult(tx -> {
            fixture = ScopeContentFixture.create(em);
            long user = fixture.user(Actor.ADMIN);
            customer = "cus_initial_" + user; paymentMethod = "pm_initial_" + user; account = "acct_initial_" + user;
            em.createNativeQuery("UPDATE users SET email_verified_at = NOW(6) WHERE id = :id").setParameter("id", user).executeUpdate();
            customers.save(StripeCustomerEntity.builder().userId(user).stripeCustomerId(customer)
                    .defaultPaymentMethod(paymentMethod).build());
            accounts.save(ConnectAccountEntity.builder().scopeKind(ScopeKind.TEAM).scopeId(fixture.teamId)
                    .organizationId(fixture.parentOrgId).stripeAccountId(account)
                    .onboardingStatus(OnboardingStatus.READY).chargesEnabled(true).payoutsEnabled(true).build());
            itemId = items.save(PaymentItemEntity.builder().teamId(fixture.teamId).organizationId(fixture.parentOrgId)
                    .name("月会費").type(PaymentItemType.MONTHLY_FEE).amount(BigDecimal.valueOf(3000)).currency("JPY")
                    .isRecurring(true).billingInterval(BillingInterval.MONTHLY).build()).getId();
            em.flush();
        });
        token = tokens.issueAccessToken(fixture.user(Actor.ADMIN), List.of("USER"));
        var pi = new StripePaymentProvider.PaymentIntentInfo("pi_initial_retry", "pi_initial_retry_secret", "succeeded");
        when(stripe.createAndConfirmDestinationPaymentIntent(anyLong(), eq("JPY"), eq(customer),
                anyLong(), eq(account), any(), eq(paymentMethod), anyString())).thenReturn(pi);
        when(stripe.retrievePaymentIntentClientSecret("pi_initial_retry")).thenReturn(pi);
        when(stripe.createProduct(anyString(), eq(itemId), anyString())).thenReturn("prod_initial_retry");
        when(stripe.createRecurringPrice(anyString(), any(), eq("JPY"), eq(BillingInterval.MONTHLY), anyString()))
                .thenAnswer(call -> call.<String>getArgument(4).contains("surcharge") ? "price_fee_retry" : "price_initial_retry");
        when(stripe.createSubscription(anyString(), anyList(), anyString(), anyString(), any(), anyLong(), anyString()))
                .thenThrow(new BusinessException(PaymentErrorCode.STRIPE_API_ERROR))
                .thenReturn(new StripePaymentProvider.SubscriptionInfo("sub_initial_retry", "active", 2000000000L));
    }

    @AfterEach
    void cleanup() {
        if (fixture == null) return;
        new TransactionTemplate(tm).executeWithoutResult(tx -> {
            if (itemId != 0L) {
                em.createNativeQuery("DELETE FROM member_payments WHERE payment_item_id = :item")
                        .setParameter("item", itemId).executeUpdate();
                em.createNativeQuery("DELETE FROM membership_approval_attempts WHERE payment_item_id = :item")
                        .setParameter("item", itemId).executeUpdate();
                em.createNativeQuery("DELETE FROM membership_subscriptions WHERE payment_item_id = :item")
                        .setParameter("item", itemId).executeUpdate();
                em.createNativeQuery("DELETE FROM escrow_transactions WHERE source_kind = 'MEMBERSHIP' AND source_id = :item")
                        .setParameter("item", itemId).executeUpdate();
                em.createNativeQuery("DELETE FROM payment_items WHERE id = :item")
                        .setParameter("item", itemId).executeUpdate();
            }
            em.createNativeQuery("DELETE FROM connect_accounts WHERE scope_kind = 'TEAM' AND scope_id = :team")
                    .setParameter("team", fixture.teamId).executeUpdate();
            em.createNativeQuery("DELETE FROM stripe_customers WHERE user_id IN (:users)")
                    .setParameter("users", fixture.users.values()).executeUpdate();
            em.createNativeQuery("DELETE FROM email_outbox WHERE user_id IN (:users)")
                    .setParameter("users", fixture.users.values()).executeUpdate();
            fixture.delete(em);
        });
    }

    @Test void 外部応答失敗後も同じ承認の初回請求と継続加入を一件に回収する() throws Exception {
        String path = "/api/v1/payment-items/" + itemId + "/subscribe";
        long user = fixture.user(Actor.ADMIN);
        String challenge = approve(path, user);
        mvc.perform(post(path).header("Authorization", bearer(token)).contentType(MediaType.APPLICATION_JSON).content(challenge))
                .andExpect(status().is5xxServerError());
        mvc.perform(post(path).header("Authorization", bearer(token)).contentType(MediaType.APPLICATION_JSON).content(challenge))
                .andExpect(status().isCreated());
        mvc.perform(post(path).header("Authorization", bearer(token)).contentType(MediaType.APPLICATION_JSON).content(challenge))
                .andExpect(status().isCreated());
        String otherToken = tokens.issueAccessToken(user, List.of("USER"));
        mvc.perform(post(path).header("Authorization", bearer(otherToken)).contentType(MediaType.APPLICATION_JSON).content(challenge))
                .andExpect(status().isConflict());
        verify(stripe, times(1)).createAndConfirmDestinationPaymentIntent(anyLong(), eq("JPY"), eq(customer),
                anyLong(), eq(account), any(), eq(paymentMethod), anyString());
        Long count = new TransactionTemplate(tm).execute(tx -> ((Number) em.createNativeQuery(
                "SELECT count(*) FROM membership_subscriptions WHERE payment_item_id = :id").setParameter("id", itemId).getSingleResult()).longValue());
        assertThat(count).isEqualTo(1L);
    }
    @Test void 承認後に払い手が退会した場合は起票せず停止する() throws Exception {
        String path = "/api/v1/payment-items/" + itemId + "/subscribe";
        long user = fixture.user(Actor.ADMIN);
        String challenge = approve(path, user);
        new TransactionTemplate(tm).executeWithoutResult(tx -> em.createNativeQuery(
                "UPDATE users SET deleted_at = NOW(6) WHERE id = :id").setParameter("id", user).executeUpdate());
        mvc.perform(post(path).header("Authorization", bearer(token)).contentType(MediaType.APPLICATION_JSON).content(challenge))
                .andExpect(status().isConflict());
        verifyNoInteractions(stripe);
    }

    @Test void 課金起票中の退会受付はユーザー行の確定まで待つ() throws Exception {
        String path = "/api/v1/payment-items/" + itemId + "/subscribe";
        long user = fixture.user(Actor.ADMIN);
        String challenge = approve(path, user);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch paymentCommitting = new CountDownLatch(1);
        CountDownLatch allowCommit = new CountDownLatch(1);
        when(stripe.createAndConfirmDestinationPaymentIntent(anyLong(), eq("JPY"), eq(customer),
                anyLong(), eq(account), any(), eq(paymentMethod), anyString())).thenAnswer(call -> {
                    long paymentConnection = ((Number) em.createNativeQuery("SELECT CONNECTION_ID()").getSingleResult()).longValue();
                    assertThat(connectionHoldingUserLock(user)).isNotEqualTo(paymentConnection);
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override
                        public void beforeCommit(boolean readOnly) {
                            paymentCommitting.countDown();
                            awaitRelease(allowCommit);
                        }
                    });
                    entered.countDown();
                    awaitRelease(release);
                    return new StripePaymentProvider.PaymentIntentInfo("pi_locked", "pi_locked_secret", "succeeded");
                });
        doReturn(new StripePaymentProvider.SubscriptionInfo("sub_locked", "active", 2000000000L))
                .when(stripe).createSubscription(anyString(), anyList(), anyString(), anyString(), any(), anyLong(), anyString());
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var purchase = executor.submit(() -> mvc.perform(post(path).header("Authorization", bearer(token))
                    .contentType(MediaType.APPLICATION_JSON).content(challenge)).andReturn().getResponse().getStatus());
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            CountDownLatch withdrawalStarted = new CountDownLatch(1);
            var withdrawal = executor.submit(() -> {
                withdrawalStarted.countDown();
                return new TransactionTemplate(tm).execute(tx -> {
                    em.createNativeQuery("UPDATE users SET deleted_at = NOW(6) WHERE id = :id")
                            .setParameter("id", user).executeUpdate();
                    return ((Number) em.createNativeQuery("SELECT count(*) FROM membership_subscriptions WHERE payment_item_id = :id")
                            .setParameter("id", itemId).getSingleResult()).longValue();
                });
            });
            assertThat(withdrawalStarted.await(5, TimeUnit.SECONDS)).isTrue();
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> withdrawal.get(300, TimeUnit.MILLISECONDS))
                    .isInstanceOf(java.util.concurrent.TimeoutException.class);
            release.countDown();
            assertThat(paymentCommitting.await(10, TimeUnit.SECONDS)).isTrue();
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> withdrawal.get(300, TimeUnit.MILLISECONDS))
                    .isInstanceOf(java.util.concurrent.TimeoutException.class);
            allowCommit.countDown();
            assertThat(purchase.get(10, TimeUnit.SECONDS)).isEqualTo(201);
            assertThat(withdrawal.get(10, TimeUnit.SECONDS)).isEqualTo(1L);
        } finally {
            release.countDown();
            allowCommit.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(15, TimeUnit.SECONDS))
                    .as("作成したデータの後始末前に両接続が終了する").isTrue();
        }
    }

    private long connectionHoldingUserLock(long user) throws SQLException {
        // ロック所有接続は専用テストコンテナの MySQL から観測する。
        try (var observer = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             var statement = observer.prepareStatement("""
                     SELECT owner.PROCESSLIST_ID
                     FROM performance_schema.data_locks held
                     JOIN performance_schema.threads owner ON owner.THREAD_ID = held.THREAD_ID
                     WHERE held.OBJECT_SCHEMA = ? AND held.OBJECT_NAME = 'users'
                       AND held.INDEX_NAME = 'PRIMARY' AND held.LOCK_TYPE = 'RECORD'
                       AND held.LOCK_STATUS = 'GRANTED' AND held.LOCK_MODE LIKE 'X%'
                       AND held.LOCK_DATA = ?
                     """)) {
            LockDataPageResidency.touch(observer, "users", user);
            statement.setString(1, MYSQL.getDatabaseName());
            statement.setString(2, Long.toString(user));
            try (var result = statement.executeQuery()) {
                assertThat(result.next()).as("users の実行ロック").isTrue();
                return result.getLong(1);
            }
        }
    }

    private static void awaitRelease(CountDownLatch latch) {
        try {
            if (!latch.await(15, TimeUnit.SECONDS)) throw new AssertionError("決済試練の待機が満了");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private String approve(String path, long user) throws Exception {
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
        return challenge;
    }
    private String bearer(String value) { return "Bearer " + value; }
}
