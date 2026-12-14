package com.mannschaft.app.auth.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import static org.mockito.Mockito.mock;

/** 支払い承認は検証前に消費できず、存在しない承認も拒否する。 */
class PaymentApprovalStoreTest {

    @Test
    void 新しい取引を開始できる() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        PaymentApprovalStore store = new PaymentApprovalStore(redis, Duration.ofMinutes(5));
        PaymentApprovalStore.Binding binding = new PaymentApprovalStore.Binding(
                "user", "session", "purchase", "organization", "purchase-key",
                1000L, "JPY", "price-and-credits", "payment-method");

        assertThat(store.create("new-id", binding)).isTrue();
    }

    @Test
    void 存在しない承認は検証も消費もできない() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        PaymentApprovalStore store = new PaymentApprovalStore(redis, Duration.ofMinutes(5));
        PaymentApprovalStore.Binding binding = new PaymentApprovalStore.Binding(
                "user", "session", "purchase", "organization", "purchase-key",
                1000L, "JPY", "price-and-credits", "payment-method");

        assertThat(store.verify("missing", binding)).isFalse();
        assertThat(store.consume("missing", binding)).isFalse();
    }
}
