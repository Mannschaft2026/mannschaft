package com.mannschaft.app.payment;

import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.common.util.SessionHashUtil;
import com.mannschaft.app.payment.entity.MembershipCardSetupEntity;
import com.mannschaft.app.payment.entity.StripeCustomerEntity;
import com.mannschaft.app.payment.repository.MembershipCardSetupRepository;
import com.mannschaft.app.payment.repository.StripeCustomerRepository;
import com.mannschaft.app.payment.service.MembershipCardApprovalService;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** カード登録の本人・セッション境界を既存の正規HTTP入口で検証する。 */
class PaymentMethodSelfScopeContractIT extends AbstractMySqlIntegrationTest {
    private static final String CARD = "/api/v1/me/payment-methods";
    private static final String APPROVAL = CARD + "/setup-intent/approvals";

    @Autowired private MockMvc mvc;
    @Autowired private AuthTokenService accessTokens;
    @Autowired private PaymentApprovalStore store;
    @Autowired private MembershipCardApprovalService cards;
    @Autowired private StripeCustomerRepository customers;
    @Autowired private MembershipCardSetupRepository cardSetups;
    @Autowired private JdbcTemplate jdbc;
    @MockitoBean private StripePaymentProvider stripe;

    private Session owner;
    private Session other;

    @BeforeEach
    void setUp() {
        stubApprovalRedis();
        owner = createSession();
        other = createSession();
    }

    private void stubApprovalRedis() {
        var counters = new HashMap<String, Long>();
        when(redisTemplate.execute(org.mockito.ArgumentMatchers.<RedisScript<Long>>any(),
                argThat(keys -> keys.size() == 1 && keys.getFirst().startsWith("mannschaft:payment-approval-rate:"))))
                .thenAnswer(call -> counters.merge(call.<List<String>>getArgument(1).getFirst(), 1L, Long::sum));
        var approvals = new HashMap<String, String>();
        var values = redisTemplate.opsForValue();
        when(values.setIfAbsent(startsWith("mannschaft:payment-approval:"), any(String.class), any(Duration.class)))
                .thenAnswer(call -> approvals.putIfAbsent(call.getArgument(0), call.getArgument(1)) == null);
        when(values.get(startsWith("mannschaft:payment-approval:")))
                .thenAnswer(call -> approvals.get(call.getArgument(0)));
    }

    @AfterEach
    void deleteFixtures() {
        for (Session session : new Session[]{owner, other}) {
            if (session != null) {
                jdbc.update("DELETE FROM membership_card_setups WHERE user_id = ?", session.userId());
                jdbc.update("DELETE FROM stripe_customers WHERE user_id = ?", session.userId());
                jdbc.update("DELETE FROM users WHERE id = ?", session.userId());
            }
        }
    }

    @Test
    @DisplayName("PaymentMethodController#prepare はログイン中の本人と各自のセッションに承認を結び付ける")
    void preparesSeparateApprovals() throws Exception {
        String ownerApproval = prepare(owner);
        String otherApproval = prepare(other);

        assertThat(ownerApproval).isNotEqualTo(otherApproval);
        assertThat(store.isPending(ownerApproval, cards.binding(owner.approvalActor()))).isTrue();
        assertThat(store.isPending(otherApproval, cards.binding(other.approvalActor()))).isTrue();
        assertThat(store.isPending(ownerApproval, cards.binding(other.approvalActor()))).isFalse();
        verifyNoInteractions(stripe);
    }

    /**
     * PaymentMethodController#beginPasskey、PaymentMethodController#completePasskey、
     * PaymentMethodController#sendEmail、PaymentMethodController#verifyEmail は、
     * 承認を作った利用者以外のセッションで本人確認の処理を開始・確定できない。
     */
    @Test
    void anotherUserCannotVerifyAnExistingApproval() throws Exception {
        String approval = prepare(owner);
        String identifier = "{\"approvalId\":\"" + approval + "\"}";
        String assertion = """
                {"approvalId":"%s","assertion":{"credentialId":"fixture",
                  "authenticatorData":"fixture","clientDataJson":"fixture","signature":"fixture","signCount":1}}
                """.formatted(approval);
        String code = "{\"approvalId\":\"" + approval + "\",\"code\":\"123456\"}";

        assertApprovalRequired("/passkey/begin", identifier);
        assertApprovalRequired("/passkey/complete", assertion);
        assertApprovalRequired("/email/send", identifier);
        assertApprovalRequired("/email/verify", code);

        assertThat(store.isPending(approval, cards.binding(owner.approvalActor()))).isTrue();
        verifyNoInteractions(stripe);
    }

    /**
     * PaymentMethodController#createSetupIntent と PaymentMethodController#confirmPaymentMethod の双方で、
     * 他人の承認や登録試行は本人のカード設定を変更しない。
     */
    @Test
    void anotherUserCannotStartOrConfirmCardSetup() throws Exception {
        String approval = prepare(owner);
        String setupIntent = "seti_scope_" + UUID.randomUUID();
        var customer = customers.findByUserId(owner.userId()).orElseThrow();
        var setup = new MembershipCardSetupEntity(UUID.fromString(approval), owner.userId(),
                owner.approvalActor().sessionHash(), customer.getStripeCustomerId(),
                customer.getDefaultPaymentMethod(), Instant.now().plusSeconds(300));
        setup.recordSetup(customer, setupIntent);
        cardSetups.saveAndFlush(setup);

        mvc.perform(post(CARD + "/setup-intent").header("Authorization", other.bearer())
                        .header("Payment-Approval-Id", approval))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("PAYMENT_APPROVAL_001"));
        mvc.perform(post(CARD + "/confirm").header("Authorization", other.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"setupIntentId\":\"" + setupIntent + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("PAYMENT_APPROVAL_001"));

        assertThat(customers.findByUserId(owner.userId()).orElseThrow().getDefaultPaymentMethod())
                .isEqualTo(owner.method());
        assertThat(customers.findByUserId(other.userId()).orElseThrow().getDefaultPaymentMethod())
                .isEqualTo(other.method());
        verifyNoInteractions(stripe);
    }

    private void assertApprovalRequired(String operation, String body) throws Exception {
        mvc.perform(post(APPROVAL + operation).header("Authorization", other.bearer())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("PAYMENT_APPROVAL_001"));
    }

    private String prepare(Session session) throws Exception {
        return JsonPath.read(mvc.perform(post(APPROVAL + "/prepare").header("Authorization", session.bearer()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.data.approvalId");
    }

    private Session createSession() {
        String suffix = UUID.randomUUID().toString();
        var email = MembershipTestHelper.userEmailColumns(jdbc, "card-scope-" + suffix + "@example.com");
        jdbc.update("""
                INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, status,
                    is_searchable, handle_searchable, contact_approval_required, online_visibility, dm_receive_from,
                    encryption_key_version, locale, timezone, reporting_restricted, follow_list_visibility,
                    care_notification_enabled, offline_only, created_at, updated_at)
                VALUES (?, ?, '契約', '試験', 'カード契約試験', 'ACTIVE', 1, 1, 1, 'NOBODY', 'ANYONE', 1,
                    'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                """, email.ciphertext(), email.lookup());
        Long userId = jdbc.queryForObject("SELECT id FROM users WHERE email_lookup = ?", Long.class, email.lookup());
        String method = "pm_scope_" + suffix;
        customers.saveAndFlush(StripeCustomerEntity.builder().userId(userId)
                .stripeCustomerId("cus_scope_" + suffix).defaultPaymentMethod(method).build());
        String token = accessTokens.issueAccessToken(userId, List.of("USER"));
        String jti = accessTokens.parseAccessToken(token).getId();
        return new Session(userId, "Bearer " + token, new PaymentApprovalActor(userId, SessionHashUtil.hash(jti)), method);
    }

    private record Session(Long userId, String bearer, PaymentApprovalActor approvalActor, String method) {}
}
