package com.mannschaft.app.payment;

import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.util.SessionHashUtil;
import com.mannschaft.app.payment.entity.StripeCustomerEntity;
import com.mannschaft.app.payment.repository.StripeCustomerRepository;
import com.mannschaft.app.payment.service.MembershipCardApprovalService;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Stripe応答の一時障害後に、同じ承認で同じカード登録試行へ戻る。 */
class MembershipCardSetupRetryIT extends AbstractMySqlIntegrationTest {
    private static final String EMAIL = "membership-card-retry@example.com";
    private static final String CUSTOMER = "cus_membership_retry_fixture";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mvc;
    @Autowired private AuthTokenService accessTokens;
    @Autowired private StripeCustomerRepository customers;
    @Autowired private MembershipCardApprovalService cards;
    @Autowired private PaymentApprovalService approvals;
    @Autowired private PaymentApprovalStore approvalStore;
    @Autowired private PlatformTransactionManager transactionManager;
    @MockitoBean private StripePaymentProvider stripe;

    @Test
    void rejectsReadingCardApprovalInsideAnotherTransaction() {
        var actor = new PaymentApprovalActor(1L, "session");
        var transaction = new TransactionTemplate(transactionManager);

        assertThatThrownBy(() -> transaction.execute(status -> cards.binding(actor)))
                .isInstanceOf(IllegalStateException.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void resumesSetupWithTheSameProviderKeyAfterAResponseFailure(boolean hasCustomer) throws Exception {
        try (var valkey = new GenericContainer<>("valkey/valkey:8-alpine").withExposedPorts(6379)) {
            valkey.start();
            var connection = new LettuceConnectionFactory(valkey.getHost(), valkey.getMappedPort(6379));
            connection.afterPropertiesSet();
            try {
                useRealValkey(new StringRedisTemplate(connection));
                long user = createUser();
                try {
                    String customerKey = "membership-card-customer-" + user;
                    if (hasCustomer) {
                        customers.saveAndFlush(StripeCustomerEntity.builder()
                                .userId(user).stripeCustomerId(CUSTOMER).build());
                    } else {
                        when(stripe.createApprovedMembershipCustomer(EMAIL, user, customerKey)).thenReturn(CUSTOMER);
                    }
                    String token = accessTokens.issueAccessToken(user, List.of("USER"));
                    String jti = accessTokens.parseAccessToken(token).getId();
                    var actor = new PaymentApprovalActor(user, SessionHashUtil.hash(jti));
                    var binding = cards.binding(actor);
                    var approvalId = approvals.prepare(binding);
                    assertThat(approvalStore.verify(approvalId.toString(), binding)).isTrue();
                    String key = "membership-card-" + approvalId;
                    when(stripe.createApprovedMembershipSetupIntent(CUSTOMER, key))
                            .thenThrow(new BusinessException(PaymentErrorCode.STRIPE_API_ERROR))
                            .thenReturn(new StripePaymentProvider.SetupIntentInfo(
                                    "seti_membership_retry", "setup_retry_test_secret", "requires_payment_method"));

                    mvc.perform(post("/api/v1/me/payment-methods/setup-intent")
                                    .header("Authorization", "Bearer " + token)
                                    .header("Payment-Approval-Id", approvalId.toString()))
                            .andExpect(status().is5xxServerError());
                    mvc.perform(post("/api/v1/me/payment-methods/setup-intent")
                                    .header("Authorization", "Bearer " + token)
                                    .header("Payment-Approval-Id", approvalId.toString()))
                            .andExpect(status().isCreated())
                            .andExpect(jsonPath("$.data.setupIntentId").value("seti_membership_retry"));

                    verify(stripe, times(2)).createApprovedMembershipSetupIntent(CUSTOMER, key);
                    verify(stripe, times(hasCustomer ? 0 : 2)).createApprovedMembershipCustomer(EMAIL, user, customerKey);
                    assertThat(jdbc.queryForObject(
                            "SELECT COUNT(*) FROM membership_card_setups WHERE user_id = ? AND setup_intent_id = ?",
                            Long.class, user, "seti_membership_retry")).isEqualTo(1L);

                    when(stripe.inspectMembershipSetupIntent("seti_membership_retry")).thenReturn(
                            new StripePaymentProvider.CompletedSetupIntent(CUSTOMER, "pm_membership_retry", "succeeded"));
                    assertThat(cards.confirm(actor, "seti_membership_retry")).isEqualTo("pm_membership_retry");
                    assertThat(cards.confirm(actor, "seti_membership_retry")).isEqualTo("pm_membership_retry");
                    verify(stripe, times(1)).setApprovedMembershipDefault(CUSTOMER, "pm_membership_retry",
                            "membership-card-default-" + approvalId);
                    assertThat(customers.findByUserId(user).orElseThrow().getDefaultPaymentMethod())
                            .isEqualTo("pm_membership_retry");
                } finally {
                    jdbc.update("DELETE FROM membership_card_setups WHERE user_id = ?", user);
                    jdbc.update("DELETE FROM stripe_customers WHERE user_id = ?", user);
                    jdbc.update("DELETE FROM users WHERE id = ?", user);
                }
            } finally {
                connection.destroy();
            }
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void useRealValkey(StringRedisTemplate realRedis) {
        when(redisTemplate.opsForValue()).thenReturn(realRedis.opsForValue());
        doAnswer(invocation -> {
            Object[] raw = invocation.getRawArguments();
            return realRedis.execute((RedisScript) raw[0], (List<String>) raw[1], (Object[]) raw[2]);
        }).when(redisTemplate).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }

    private Long createUser() {
        var emailColumns = MembershipTestHelper.userEmailColumns(jdbc, EMAIL);
        jdbc.update("""
                INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, status,
                    is_searchable, handle_searchable, contact_approval_required,
                    online_visibility, dm_receive_from, encryption_key_version,
                    locale, timezone, reporting_restricted, follow_list_visibility,
                    care_notification_enabled, offline_only, created_at, updated_at)
                VALUES (?, ?, '本人', '確認', '本人 確認', 'ACTIVE',
                    1, 1, 1, 'NOBODY', 'ANYONE', 1,
                    'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())
                """, emailColumns.ciphertext(), emailColumns.lookup());
        return jdbc.queryForObject("SELECT id FROM users WHERE email_lookup = ?", Long.class, emailColumns.lookup());
    }
}
