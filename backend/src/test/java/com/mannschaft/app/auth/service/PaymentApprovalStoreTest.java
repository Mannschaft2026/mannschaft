package com.mannschaft.app.auth.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

class PaymentApprovalStoreTest {
    private static final GenericContainer<?> VALKEY = new GenericContainer<>(DockerImageName.parse("valkey/valkey:8-alpine"))
            .withExposedPorts(6379);
    private static LettuceConnectionFactory factory;
    private static StringRedisTemplate redis;
    private static final PaymentApprovalStore.Binding BINDING = new PaymentApprovalStore.Binding(
            "user", "session", "purchase", "organization", "purchase-key", 1000L, "JPY", "price-and-credits", "payment-method");

    @BeforeAll
    static void start() {
        VALKEY.start();
        factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(VALKEY.getHost(), VALKEY.getFirstMappedPort()));
        factory.afterPropertiesSet();
        factory.start();
        redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();
    }

    @AfterAll
    static void stop() {
        if (factory != null) factory.destroy();
        VALKEY.stop();
    }

    @Test
    void 検証と消費は同一取引で一度だけ成功し消費後は再生成できない() {
        var store = new PaymentApprovalStore(redis, Duration.ofMinutes(1));
        assertThat(store.isPending("one", BINDING)).isFalse();
        assertThat(store.create("one", BINDING)).isTrue();
        assertThat(store.isPending("one", BINDING)).isTrue();
        assertThat(store.create("one", BINDING)).isFalse();
        assertThat(store.consume("one", BINDING)).isFalse();
        var other = new PaymentApprovalStore.Binding("user", "other-session", "purchase", "organization", "purchase-key", 1000L, "JPY", "price-and-credits", "payment-method");
        assertThat(store.isPending("one", other)).isFalse();
        assertThat(store.verify("one", other)).isFalse();
        assertThat(store.verify("one", BINDING)).isTrue();
        assertThat(store.isPending("one", BINDING)).isFalse();
        assertThat(store.verify("one", BINDING)).isFalse();
        assertThat(store.consume("one", other)).isFalse();
        assertThat(store.consume("one", BINDING)).isTrue();
        assertThat(store.consume("one", BINDING)).isFalse();
        assertThat(store.verify("one", BINDING)).isFalse();
        assertThat(store.create("one", BINDING)).isFalse();
    }

    @Test
    void 全ての取引項目に束縛される() {
        var store = new PaymentApprovalStore(redis, Duration.ofMinutes(1));
        assertThat(store.create("binding", BINDING)).isTrue();
        var alternatives = java.util.List.of(
            new PaymentApprovalStore.Binding("other", "session", "purchase", "organization", "purchase-key", 1000L, "JPY", "price-and-credits", "payment-method"),
            new PaymentApprovalStore.Binding("user", "session", "other", "organization", "purchase-key", 1000L, "JPY", "price-and-credits", "payment-method"),
            new PaymentApprovalStore.Binding("user", "session", "purchase", "other", "purchase-key", 1000L, "JPY", "price-and-credits", "payment-method"),
            new PaymentApprovalStore.Binding("user", "session", "purchase", "organization", "other", 1000L, "JPY", "price-and-credits", "payment-method"),
            new PaymentApprovalStore.Binding("user", "session", "purchase", "organization", "purchase-key", 1001L, "JPY", "price-and-credits", "payment-method"),
            new PaymentApprovalStore.Binding("user", "session", "purchase", "organization", "purchase-key", 1000L, "USD", "price-and-credits", "payment-method"),
            new PaymentApprovalStore.Binding("user", "session", "purchase", "organization", "purchase-key", 1000L, "JPY", "other", "payment-method"),
            new PaymentApprovalStore.Binding("user", "session", "purchase", "organization", "purchase-key", 1000L, "JPY", "price-and-credits", "other"));
        for (var other : alternatives) assertThat(store.verify("binding", other)).isFalse();
        assertThat(store.verify("binding", BINDING)).isTrue();
        for (var other : alternatives) assertThat(store.consume("binding", other)).isFalse();
        assertThat(store.consume("binding", BINDING)).isTrue();
    }

    @Test
    void 期限切れでは検証も消費もできない() throws InterruptedException {
        var store = new PaymentApprovalStore(redis, Duration.ofMillis(100));
        assertThat(store.create("expiry", BINDING)).isTrue();
        Thread.sleep(250);
        assertThat(store.isPending("expiry", BINDING)).isFalse();
        assertThat(store.verify("expiry", BINDING)).isFalse();
        assertThat(store.consume("expiry", BINDING)).isFalse();
    }

    @Test
    void 検証しても元の期限は延びない() throws InterruptedException {
        var store = new PaymentApprovalStore(redis, Duration.ofMillis(600));
        assertThat(store.create("ttl", BINDING)).isTrue();
        Thread.sleep(350);
        assertThat(store.verify("ttl", BINDING)).isTrue();
        Thread.sleep(350);
        assertThat(store.consume("ttl", BINDING)).isFalse();
    }

    @Test
    void 並行した確認と消費はそれぞれ一回だけ成功する() throws Exception {
        var store = new PaymentApprovalStore(redis, Duration.ofMinutes(1));
        assertThat(store.create("race", BINDING)).isTrue();
        assertThat(race(() -> store.verify("race", BINDING))).isEqualTo(1);
        assertThat(race(() -> store.consume("race", BINDING))).isEqualTo(1);
    }

    @Test
    void 消費済みの同じ操作だけを元の期限内に再試行できる() {
        var store = new PaymentApprovalStore(redis, Duration.ofSeconds(2));
        var other = new PaymentApprovalStore.Binding("user", "other-session", "purchase", "organization",
                "purchase-key", 1000L, "JPY", "price-and-credits", "payment-method");
        assertThat(store.create("retry", BINDING)).isTrue();
        assertThat(store.consumeForRetry("retry", BINDING)).isFalse();
        assertThat(store.verify("retry", BINDING)).isTrue();
        assertThat(store.consumeForRetry("retry", BINDING)).isTrue();
        assertThat(store.consumeForRetry("retry", BINDING)).isTrue();
        assertThat(store.consumeForRetry("retry", other)).isFalse();
        assertThat(store.verify("retry", BINDING)).isFalse();
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(4))
                .until(() -> !store.consumeForRetry("retry", BINDING));
    }

    @Test
    void 元の絶対期限を同じ消費済み承認だけ確認できる() {
        var store = new PaymentApprovalStore(redis, Duration.ofMinutes(1));
        var other = new PaymentApprovalStore.Binding("user", "other-session", "purchase", "organization",
                "purchase-key", 1000L, "JPY", "price-and-credits", "payment-method");
        Instant before = Instant.now();
        assertThat(store.create("consumed-expiry", BINDING)).isTrue();
        assertThat(store.consumedExpiresAt("consumed-expiry", BINDING)).isEmpty();
        assertThat(store.verify("consumed-expiry", BINDING)).isTrue();
        assertThat(store.consumedExpiresAt("consumed-expiry", BINDING)).isEmpty();
        assertThat(store.consume("consumed-expiry", BINDING)).isTrue();
        var expiry = store.consumedExpiresAt("consumed-expiry", BINDING);
        assertThat(expiry).isPresent();
        assertThat(expiry.orElseThrow()).isAfter(before).isBefore(Instant.now().plusSeconds(60));
        assertThat(store.consumedExpiresAt("consumed-expiry", BINDING)).isEqualTo(expiry);
        assertThat(store.consumedExpiresAt("consumed-expiry", other)).isEmpty();
    }

    @Test
    void 金額なしとゼロ円は異なる束縛として単回消費される() {
        var store = new PaymentApprovalStore(redis, Duration.ofMinutes(1));
        var action = new PaymentApprovalStore.ActionBinding("1", "token", "PORTAL", "org", "customer", "details");
        var changed = new PaymentApprovalStore.ActionBinding("1", "token", "PORTAL", "org", "other", "details");
        var zero = new PaymentApprovalStore.ZeroAmountBinding("1", "token", "PORTAL", "org", "customer", "JPY", "details", "method");
        assertThat(store.create("no-money", action)).isTrue();
        assertThat(store.verify("no-money", changed)).isFalse();
        assertThat(store.verify("no-money", zero)).isFalse();
        assertThat(store.verify("no-money", action)).isTrue();
        assertThat(store.consume("no-money", zero)).isFalse();
        assertThat(store.isConsumed("no-money", action)).isFalse();
        assertThat(store.consume("no-money", action)).isTrue();
        assertThat(store.isConsumed("no-money", action)).isTrue();
        assertThat(store.isConsumed("no-money", changed)).isFalse();
        assertThat(store.consume("no-money", action)).isFalse();
        assertThat(store.create("zero-money", zero)).isTrue();
        assertThat(store.verify("zero-money", zero)).isTrue();
        assertThat(store.consume("zero-money", zero)).isTrue();
    }

    private int race(java.util.concurrent.Callable<Boolean> action) throws Exception {
        var executor = Executors.newFixedThreadPool(2);
        try {
            var start = new CountDownLatch(1);
            java.util.concurrent.Callable<Boolean> task = () -> { start.await(); return action.call(); };
            Future<Boolean> a = executor.submit(task);
            Future<Boolean> b = executor.submit(task);
            start.countDown();
            return (a.get() ? 1 : 0) + (b.get() ? 1 : 0);
        } finally { executor.shutdownNow(); }
    }
}
