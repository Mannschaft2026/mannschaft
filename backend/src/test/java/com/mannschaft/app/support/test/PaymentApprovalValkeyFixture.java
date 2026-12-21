package com.mannschaft.app.support.test;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;

/** 既存のMySQL試験構成のまま、認証・承認で使う操作を専用の実Valkeyに委譲する。 */
public final class PaymentApprovalValkeyFixture implements AutoCloseable {

    private final GenericContainer<?> valkey;
    private final LettuceConnectionFactory connection;
    private final StringRedisTemplate template;

    private PaymentApprovalValkeyFixture(GenericContainer<?> valkey, LettuceConnectionFactory connection,
            StringRedisTemplate template) {
        this.valkey = valkey;
        this.connection = connection;
        this.template = template;
    }

    public static PaymentApprovalValkeyFixture start() {
        var valkey = new GenericContainer<>(DockerImageName.parse("valkey/valkey:8-alpine")).withExposedPorts(6379);
        valkey.start();
        var connection = new LettuceConnectionFactory(valkey.getHost(), valkey.getMappedPort(6379));
        try {
            connection.afterPropertiesSet();
            var template = new StringRedisTemplate(connection);
            template.afterPropertiesSet();
            return new PaymentApprovalValkeyFixture(valkey, connection, template);
        } catch (RuntimeException | Error failure) {
            try {
                connection.destroy();
            } finally {
                valkey.close();
            }
            throw failure;
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public void installOn(StringRedisTemplate redisTemplate) {
        doReturn(template.opsForValue()).when(redisTemplate).opsForValue();
        doAnswer(invocation -> {
            Object[] arguments = invocation.getRawArguments();
            return template.execute((RedisScript) arguments[0], (List<String>) arguments[1],
                    (Object[]) arguments[2]);
        }).when(redisTemplate).execute(any(RedisScript.class), anyList(), any(Object[].class));
        doAnswer(invocation -> template.hasKey(invocation.getArgument(0, String.class)))
                .when(redisTemplate).hasKey(anyString());
        doAnswer(invocation -> template.delete(invocation.getArgument(0, String.class)))
                .when(redisTemplate).delete(anyString());
        doAnswer(invocation -> template.delete(invocation.<Collection<String>>getArgument(0)))
                .when(redisTemplate).delete(anyCollection());
        doAnswer(invocation -> template.expire(invocation.getArgument(0), invocation.getArgument(1, Duration.class)))
                .when(redisTemplate).expire(anyString(), any(Duration.class));
        doAnswer(invocation -> template.expire(invocation.getArgument(0), invocation.getArgument(1, Long.class),
                invocation.getArgument(2, TimeUnit.class)))
                .when(redisTemplate).expire(anyString(), anyLong(), any(TimeUnit.class));
        doAnswer(invocation -> template.getExpire(invocation.getArgument(0), invocation.getArgument(1)))
                .when(redisTemplate).getExpire(anyString(), any(TimeUnit.class));
    }

    @Override
    public void close() {
        try {
            connection.destroy();
        } finally {
            valkey.close();
        }
    }
}
