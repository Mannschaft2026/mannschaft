package com.mannschaft.app.auth.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.security.TrustedProxyClientIpResolver;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

class PaymentApprovalRateLimitTest {
    private static final GenericContainer<?> VALKEY = new GenericContainer<>(DockerImageName.parse("valkey/valkey:8-alpine")).withExposedPorts(6379);
    private static LettuceConnectionFactory factory;
    private static StringRedisTemplate redis;
    @BeforeAll static void start() {
        VALKEY.start();
        factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(VALKEY.getHost(), VALKEY.getFirstMappedPort()));
        factory.afterPropertiesSet(); factory.start();
        redis = new StringRedisTemplate(factory); redis.afterPropertiesSet();
    }
    @AfterAll static void stop() { if (factory != null) factory.destroy(); VALKEY.stop(); }

    @Test void 異なる承認にまたがる利用者の上限で拒否する() {
        var limit = new PaymentApprovalRateLimit(redis, new TrustedProxyClientIpResolver(""));
        var request = new MockHttpServletRequest(); request.setRemoteAddr("192.0.2.10");
        for (int i = 0; i < 10; i++) limit.check(request, new PaymentApprovalActor(1001L, "session" + i));
        assertThatThrownBy(() -> limit.check(request, new PaymentApprovalActor(1001L, "new-session")))
                .isInstanceOf(BusinessException.class);
    }
    @Test void 信頼されていない転送ヘッダを変えても接続元の上限を共有する() {
        var limit = new PaymentApprovalRateLimit(redis, new TrustedProxyClientIpResolver(""));
        var request = new MockHttpServletRequest(); request.setRemoteAddr("192.0.2.20");
        for (int i = 0; i < 100; i++) {
            request.addHeader("X-Forwarded-For", "198.51.100." + (i + 1));
            limit.check(request, new PaymentApprovalActor(2000L + i, "token-" + i));
        }
        assertThatThrownBy(() -> limit.check(request, new PaymentApprovalActor(9999L, "other-token")))
                .isInstanceOf(BusinessException.class);
    }
    @Test void Valkeyの結果が不明なら処理を拒否する() {
        var unavailable = org.mockito.Mockito.mock(StringRedisTemplate.class);
        var limit = new PaymentApprovalRateLimit(unavailable, new TrustedProxyClientIpResolver(""));
        var request = new MockHttpServletRequest(); request.setRemoteAddr("192.0.2.30");
        assertThatThrownBy(() -> limit.check(request, new PaymentApprovalActor(123L, "token")))
                .isInstanceOf(BusinessException.class);
    }
    @Test void トークン軸も利用者と独立して制限する() {
        var limit = new PaymentApprovalRateLimit(redis, new TrustedProxyClientIpResolver(""));
        var request = new MockHttpServletRequest(); request.setRemoteAddr("192.0.2.40");
        for (int i = 0; i < 10; i++) limit.check(request, new PaymentApprovalActor(3000L + i, "shared-token"));
        assertThatThrownBy(() -> limit.check(request, new PaymentApprovalActor(4000L, "shared-token")))
                .isInstanceOf(BusinessException.class);
    }

}
