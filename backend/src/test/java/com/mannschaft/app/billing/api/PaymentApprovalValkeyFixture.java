package com.mannschaft.app.billing.api;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

/** 共通承認の状態だけを Valkey の境界で模擬する。実 Valkey と二要素は専用試練で検証する。 */
final class PaymentApprovalValkeyFixture {
    private static final String APPROVAL_PREFIX = "mannschaft:payment-approval:";
    private static final String RATE_PREFIX = "mannschaft:payment-approval-rate:";
    private final AtomicInteger accesses = new AtomicInteger();

    @SuppressWarnings({"unchecked", "rawtypes"})
    PaymentApprovalValkeyFixture(StringRedisTemplate redis) {
        Map<String, String> states = new ConcurrentHashMap<>();
        var values = redis.opsForValue();
        when(values.setIfAbsent(startsWith(APPROVAL_PREFIX), anyString(), any(Duration.class)))
                .thenAnswer(invocation -> {
                    accesses.incrementAndGet();
                    return states.putIfAbsent(invocation.getArgument(0), invocation.getArgument(1)) == null;
                });
        when(values.get(startsWith(APPROVAL_PREFIX))).thenAnswer(invocation -> {
            accesses.incrementAndGet();
            return states.get(invocation.getArgument(0));
        });
        doAnswer(invocation -> {
            Object[] raw = invocation.getRawArguments();
            List<String> keys = (List<String>) raw[1];
            if (keys.size() != 1) return null;
            String key = keys.get(0);
            if (key.startsWith(RATE_PREFIX)) return 1L;
            Object[] args = (Object[]) raw[2];
            if (key.startsWith(APPROVAL_PREFIX) && args != null && args.length == 2) {
                accesses.incrementAndGet();
                return states.replace(key, (String) args[0], (String) args[1]) ? 1L : 0L;
            }
            return null;
        }).when(redis).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }

    int accesses() {
        return accesses.get();
    }
}
