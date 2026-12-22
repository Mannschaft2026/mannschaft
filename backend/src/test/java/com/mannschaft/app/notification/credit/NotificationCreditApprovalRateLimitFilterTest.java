package com.mannschaft.app.notification.credit;

import com.mannschaft.app.common.ratelimit.RateLimitResult;
import com.mannschaft.app.common.ratelimit.ValkeyRateLimiter;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 新しい購入確認ルートも、取引IDを作り直して送信・照合制限を回避させない。 */
class NotificationCreditApprovalRateLimitFilterTest {
    @ParameterizedTest
    @ValueSource(strings = {"prepare", "passkey/begin", "passkey/complete", "email/send", "email/verify"})
    @SuppressWarnings("unchecked")
    void 全段のルートで共通レート制限を適用する(String suffix) throws Exception {
        var limiter = mock(ValkeyRateLimiter.class);
        when(limiter.tryConsume(anyString(), anyString(), anyInt(), any()))
                .thenReturn(new RateLimitResult(false, 10, 0, 1750000020L, 20));
        ObjectProvider<ValkeyRateLimiter> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(limiter);
        var filter = new NotificationCreditApprovalRateLimitFilter(provider);
        String path = "/api/v1/organizations/10/notification-credits/approvals/" + suffix;
        var request = new MockHttpServletRequest("POST", path);
        request.setServletPath(path);
        request.setRemoteAddr("10.0.0.1");
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        assertThat(response.getStatus()).isEqualTo(429);
    }
}
