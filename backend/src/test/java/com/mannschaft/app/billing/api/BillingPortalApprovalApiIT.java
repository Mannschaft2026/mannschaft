package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.common.util.SessionHashUtil;
import com.mannschaft.app.support.test.MembershipTestHelper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.testcontainers.containers.GenericContainer;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.List;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Portal の実 HTTP 認可境界。Stripe への gateway のみを置換する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class BillingPortalApprovalApiIT extends AbstractMySqlIntegrationTest {
    private Long actorId;
    private String customerRef;
    private static final String PATH = "/api/v1/me/billing/portal-sessions";
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean BillingCustomerPortalGateway stripe;
    @Autowired BillingPortalApprovalService portal;
    @Autowired PaymentApprovalService approvals;
    @Autowired PaymentApprovalStore store;
    @Autowired AuthTokenService tokens;
    private static GenericContainer<?> valkey;
    private static LettuceConnectionFactory connection;
    private static StringRedisTemplate realRedis;

    @BeforeAll
    static void startValkey() {
        valkey = new GenericContainer<>("valkey/valkey:8-alpine").withExposedPorts(6379);
        valkey.start();
        connection = new LettuceConnectionFactory(valkey.getHost(), valkey.getMappedPort(6379));
        connection.afterPropertiesSet();
        connection.start();
        realRedis = new StringRedisTemplate(connection);
        realRedis.afterPropertiesSet();
    }

    @AfterAll
    static void stopValkey() {
        if (connection != null) connection.destroy();
        if (valkey != null) valkey.stop();
    }

    @BeforeEach
    void seed() {
        String email = "billing-portal-approval-" + UUID.randomUUID() + "@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(jdbc, email);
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
        actorId = jdbc.queryForObject("SELECT id FROM users WHERE email_lookup = ?", Long.class, emailColumns.lookup());
        customerRef = "cus_portal_approval_" + actorId;
        UUID id = UUID.randomUUID();
        byte[] bytes = ByteBuffer.allocate(16).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array();
        jdbc.update("""
                INSERT INTO billing_customers (id, scope_kind, scope_id, psp_customer_ref, status,
                    provision_attempts, version, created_at, updated_at)
                VALUES (?, 'USER', ?, ?, 'ACTIVE', 0, 0, CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6))
                """, bytes, actorId, customerRef);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void useRealValkey() {
        when(redisTemplate.opsForValue()).thenReturn(realRedis.opsForValue());
        doAnswer(invocation -> {
            Object[] raw = invocation.getRawArguments();
            return realRedis.execute((RedisScript) raw[0], (List<String>) raw[1], (Object[]) raw[2]);
        }).when(redisTemplate).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request(
            String token, String key, UUID transactionId) {
        String body = "{\"scopeKind\":\"USER\",\"scopeId\":" + actorId
                + (transactionId == null ? "}" : ",\"transactionId\":\"" + transactionId + "\"}");
        return post(PATH).header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    @Test
    void 承認済みの同一試行だけを再利用しセッションとCustomer変更と失効を拒否する() throws Exception {
        useRealValkey();
        String token = tokens.issueAccessToken(actorId, List.of("USER"));
        String secondToken = tokens.issueAccessToken(actorId, List.of("USER"));
        var actor = new PaymentApprovalActor(actorId, SessionHashUtil.hash(tokens.parseAccessToken(token).getId()));
        var binding = portal.resolve(actor, EntitlementScopeKind.USER, actorId).binding();
        UUID id = approvals.prepare(binding);
        org.assertj.core.api.Assertions.assertThat(store.verify(id.toString(), binding)).isTrue();
        String key = UUID.randomUUID().toString();
        when(stripe.createSession(any())).thenReturn(new BillingCustomerPortalResult("https://billing.stripe.com/session/test", Instant.now()));
        mvc.perform(request(token, key, id)).andExpect(status().isCreated());
        mvc.perform(request(token, key, id)).andExpect(status().isCreated());
        UUID differentApproval = approvals.prepare(binding);
        org.assertj.core.api.Assertions.assertThat(store.verify(differentApproval.toString(), binding)).isTrue();
        mvc.perform(request(token, key, differentApproval)).andExpect(status().isConflict());
        mvc.perform(request(secondToken, key, id)).andExpect(status().is4xxClientError());
        jdbc.update("UPDATE billing_customers SET psp_customer_ref=? WHERE scope_kind='USER' AND scope_id=?", customerRef + "_changed", actorId);
        mvc.perform(request(token, key, id)).andExpect(status().is4xxClientError());
        jdbc.update("UPDATE billing_customers SET psp_customer_ref=? WHERE scope_kind='USER' AND scope_id=?", customerRef, actorId);
        realRedis.delete(realRedis.keys("mannschaft:payment-approval:*"));
        mvc.perform(request(token, key, id)).andExpect(status().is4xxClientError());
        verify(stripe, times(1)).createSession(any());
    }

    @Test
    void 未確認の承認IDではStripeを呼ばない() throws Exception {
        String token = tokens.issueAccessToken(actorId, List.of("USER"));
        mvc.perform(request(token, UUID.randomUUID().toString(), UUID.randomUUID()))
                .andExpect(status().is4xxClientError());
        verifyNoInteractions(stripe);
    }

    @Test
    void 承認なしの直接発行は拒否しStripeを呼ばない() throws Exception {
        when(stripe.createSession(any())).thenReturn(new BillingCustomerPortalResult("https://example.test/portal", Instant.now()));
        String token = tokens.issueAccessToken(actorId, List.of("USER"));
        mvc.perform(request(token, UUID.randomUUID().toString(), null))
                .andExpect(status().is4xxClientError());
        verifyNoInteractions(stripe);
    }
}
