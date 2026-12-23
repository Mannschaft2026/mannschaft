package com.mannschaft.app.billing;

import com.mannschaft.app.payment.stripe.StripePaymentProviderImpl;
import com.stripe.Stripe;
import com.stripe.net.ApiResource;
import com.stripe.net.HttpURLConnectionClient;
import com.stripe.net.LiveStripeResponseGetter;
import com.stripe.net.StripeResponseGetter;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** 実 HTTP ソケットの読取期限と SDK 再試行を loopback のみで確認する。 */
@Isolated
@Execution(ExecutionMode.SAME_THREAD)
class StripePriceRevisionSocketTimeoutTest {
    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void 読取期限切れ後に同じキーで一度再送する() throws Exception {
        StripeResponseGetter previousGetter = ApiResource.getGlobalResponseGetter();
        String previousKey = Stripe.apiKey;
        String previousBase = Stripe.getApiBase();
        Proxy previousProxy = Stripe.getConnectionProxy();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        List<String> keys = new CopyOnWriteArrayList<>();
        AtomicLong firstArrival = new AtomicLong();
        AtomicLong secondArrival = new AtomicLong();
        server.setExecutor(executor);
        server.createContext("/v1/prices", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                keys.add(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
                if (keys.size() == 1) {
                    firstArrival.set(System.nanoTime());
                    releaseFirst.await(25, TimeUnit.SECONDS);
                } else {
                    secondArrival.set(System.nanoTime());
                    byte[] body = "{\"id\":\"price_local\",\"object\":\"price\"}".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    releaseFirst.countDown();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        try {
            server.start();
            Stripe.apiKey = "sk_test_synthetic";
            Stripe.setConnectionProxy(null);
            Stripe.overrideApiBase("http://127.0.0.1:" + server.getAddress().getPort());
            ApiResource.setGlobalResponseGetter(new LiveStripeResponseGetter(new HttpURLConnectionClient()));
            var gateway = new StripeBillingPriceProvisionGateway(new StripePaymentProviderImpl());
            var command = new BillingPriceProvisionGateway.PriceCreationCommand(
                    UUID.fromString("00000000-0000-7000-8000-000000000001"),
                    UUID.fromString("00000000-0000-7000-8000-000000000002"),
                    "prod_local", 100, "jpy", "month", 1, "EXCLUSIVE", Map.of(), "socket-test-key");

            assertThat(gateway.createPrice(command).stripePriceId()).isEqualTo("price_local");
            assertThat(keys).containsExactly("socket-test-key", "socket-test-key");
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(secondArrival.get() - firstArrival.get());
            assertThat(elapsedMillis).isBetween(7_500L, 25_000L);
        } finally {
            ApiResource.setGlobalResponseGetter(previousGetter);
            Stripe.apiKey = previousKey;
            Stripe.overrideApiBase(previousBase);
            Stripe.setConnectionProxy(previousProxy);
            releaseFirst.countDown();
            server.stop(0);
            executor.shutdownNow();
            assertThat(executor.awaitTermination(3, TimeUnit.SECONDS)).isTrue();
        }
    }
}
