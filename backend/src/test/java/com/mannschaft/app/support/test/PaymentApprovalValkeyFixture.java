package com.mannschaft.app.support.test;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.function.Executable;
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

    public void installOn(StringRedisTemplate redisTemplate) {
        installOn(redisTemplate, () -> {});
    }

    /** 付帯ロックを観測する場合だけ、検証済み承認を実Valkeyで消費する直前に同期で呼ぶ。 */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public void installOn(StringRedisTemplate redisTemplate, Executable beforeApprovalConsumption) {
        doReturn(template.opsForValue()).when(redisTemplate).opsForValue();
        doAnswer(invocation -> {
            Object[] arguments = invocation.getRawArguments();
            List<String> keys = (List<String>) arguments[1];
            Object[] scriptArguments = (Object[]) arguments[2];
            if (isApprovalConsumption(keys, scriptArguments)) beforeApprovalConsumption.execute();
            return template.execute((RedisScript) arguments[0], keys, scriptArguments);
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

    private static boolean isApprovalConsumption(List<String> keys, Object[] arguments) {
        return keys.size() == 1 && keys.getFirst().startsWith("mannschaft:payment-approval:")
                && arguments != null && arguments.length == 2
                && arguments[0] instanceof String verified && verified.startsWith("V:")
                && arguments[1] instanceof String consumed && consumed.equals("C:" + verified.substring(2));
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
