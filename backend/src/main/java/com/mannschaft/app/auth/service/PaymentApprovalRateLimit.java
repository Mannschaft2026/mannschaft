package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.AuthErrorCode;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.security.TrustedProxyClientIpResolver;
import com.mannschaft.app.common.token.SecretTokenVault;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

/** 承認IDに依存しない1分間の共有枠。利用者・トークンは10回、接続元は100回。 */
@Service
public class PaymentApprovalRateLimit {
    private static final DefaultRedisScript<Long> INCREMENT = new DefaultRedisScript<>("""
            local n = redis.call('INCR', KEYS[1])
            if n == 1 then redis.call('EXPIRE', KEYS[1], 60) end
            return n
            """, Long.class);
    private final StringRedisTemplate redis;
    private final TrustedProxyClientIpResolver clientIp;
    private final SecretTokenVault vault = new SecretTokenVault();

    public PaymentApprovalRateLimit(StringRedisTemplate redis, TrustedProxyClientIpResolver clientIp) {
        this.redis = redis;
        this.clientIp = clientIp;
    }

    public void check(HttpServletRequest request, PaymentApprovalActor actor) {
        String ip = clientIp.resolve(request);
        if (actor == null || actor.userId() == null || actor.sessionHash() == null
                || actor.sessionHash().isBlank() || ip == null || ip.isBlank()) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        increment("user", actor.userId().toString(), 10);
        increment("token", actor.sessionHash(), 10);
        increment("ip", ip, 100);
    }

    private void increment(String axis, String value, int max) {
        Long count = redis.execute(INCREMENT, List.of("mannschaft:payment-approval-rate:" + axis + ":" + vault.hash(value)));
        // 通信障害は例外として伝播し、結果が不明な場合も通さない。
        if (count == null || count < 1) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        if (count > max) throw new BusinessException(AuthErrorCode.AUTH_044);
    }
}
