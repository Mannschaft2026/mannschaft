package com.mannschaft.app.billing.api;

import com.mannschaft.app.common.security.VerifiedAccessToken;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.common.util.SessionHashUtil;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import java.util.Map;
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
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Portal の実 HTTP 認可境界。Stripe への gateway のみを置換する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class BillingPortalApprovalApiIT extends AbstractMySqlIntegrationTest {
    private static final long ACTOR = 760_101L;
    private static final String PATH = "/api/v1/me/billing/portal-sessions";
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean BillingCustomerPortalGateway stripe;
    @Autowired BillingPortalApprovalService portal;
    @Autowired PaymentApprovalService approvals;
    @Autowired PaymentApprovalStore store;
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
        jdbc.update("DELETE FROM billing_customers WHERE scope_kind='USER' AND scope_id=?", ACTOR);
        UUID id = UUID.randomUUID();
        byte[] bytes = ByteBuffer.allocate(16).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array();
        jdbc.update("""
                INSERT INTO billing_customers (id, scope_kind, scope_id, psp_customer_ref, status,
                    provision_attempts, version, created_at, updated_at)
                VALUES (?, 'USER', ?, 'cus_portal_approval_test', 'ACTIVE', 0, 0, CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6))
                """, bytes, ACTOR);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void useRealValkey() {
        when(redisTemplate.opsForValue()).thenReturn(realRedis.opsForValue());
        doAnswer(invocation -> {
            Object[] raw = invocation.getRawArguments();
            return realRedis.execute((RedisScript) raw[0], (List<String>) raw[1], (Object[]) raw[2]);
        }).when(redisTemplate).execute(any(RedisScript.class), anyList(), any());
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request(
            String jti, String key, UUID transactionId) {
        var auth = new UsernamePasswordAuthenticationToken(String.valueOf(ACTOR), null, List.of());
        auth.setDetails(Map.of("jti", jti));
        return post(PATH).with(authentication(auth))
                .requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, new VerifiedAccessToken(ACTOR, jti, 9999999999L))
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content("{\"scopeKind\":\"USER\",\"scopeId\":" + ACTOR + ",\"transactionId\":\"" + transactionId + "\"}");
    }

    @Test
    void 承認済みの同一試行だけを再利用しセッションとCustomer変更と失効を拒否する() throws Exception {
        useRealValkey();
        var actor = new PaymentApprovalActor(ACTOR, SessionHashUtil.hash("portal-test-jti"));
        var binding = portal.resolve(actor, EntitlementScopeKind.USER, ACTOR).binding();
        UUID id = approvals.prepare(binding);
        org.assertj.core.api.Assertions.assertThat(store.verify(id.toString(), binding)).isTrue();
        String key = UUID.randomUUID().toString();
        when(stripe.createSession(any())).thenReturn(new BillingCustomerPortalResult("https://billing.stripe.com/session/test", Instant.now()));
        mvc.perform(request("portal-test-jti", key, id)).andExpect(status().isCreated());
        mvc.perform(request("portal-test-jti", key, id)).andExpect(status().isCreated());
        mvc.perform(request("another-jti", key, id)).andExpect(status().is4xxClientError());
        jdbc.update("UPDATE billing_customers SET psp_customer_ref='cus_changed' WHERE scope_kind='USER' AND scope_id=?", ACTOR);
        mvc.perform(request("portal-test-jti", key, id)).andExpect(status().is4xxClientError());
        jdbc.update("UPDATE billing_customers SET psp_customer_ref='cus_portal_approval_test' WHERE scope_kind='USER' AND scope_id=?", ACTOR);
        realRedis.delete(realRedis.keys("mannschaft:payment-approval:*"));
        mvc.perform(request("portal-test-jti", key, id)).andExpect(status().is4xxClientError());
        verify(stripe, times(1)).createSession(any());
    }

    @Test
    void 未確認の承認IDではStripeを呼ばない() throws Exception {
        var auth = new UsernamePasswordAuthenticationToken(String.valueOf(ACTOR), null, List.of());
        auth.setDetails(Map.of("jti", "portal-test-jti"));
        mvc.perform(post(PATH).with(authentication(auth))
                        .requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, new VerifiedAccessToken(ACTOR, "portal-test-jti", 9999999999L))
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scopeKind\":\"USER\",\"scopeId\":" + ACTOR + ",\"transactionId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().is4xxClientError());
        verifyNoInteractions(stripe);
    }

    @Test
    void 承認なしの直接発行は拒否しStripeを呼ばない() throws Exception {
        when(stripe.createSession(any())).thenReturn(new BillingCustomerPortalResult("https://example.test/portal", Instant.now()));
        var auth = new UsernamePasswordAuthenticationToken(String.valueOf(ACTOR), null, List.of());
        auth.setDetails(Map.of("jti", "portal-test-jti"));
        mvc.perform(post(PATH).with(authentication(auth))
                        .requestAttr(VerifiedAccessToken.REQUEST_ATTRIBUTE, new VerifiedAccessToken(ACTOR, "portal-test-jti", 9999999999L))
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scopeKind\":\"USER\",\"scopeId\":" + ACTOR + "}"))
                .andExpect(status().is4xxClientError());
        verifyNoInteractions(stripe);
    }
}
