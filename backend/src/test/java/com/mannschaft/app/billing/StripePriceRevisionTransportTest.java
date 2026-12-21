package com.mannschaft.app.billing;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.PaymentErrorCode;
import com.mannschaft.app.payment.stripe.StripePaymentProviderImpl;
import com.stripe.Stripe;
import com.stripe.exception.ApiConnectionException;
import com.stripe.exception.StripeException;
import com.stripe.net.ApiResource;
import com.stripe.net.HttpClient;
import com.stripe.net.HttpHeaders;
import com.stripe.net.LiveStripeResponseGetter;
import com.stripe.net.StripeRequest;
import com.stripe.net.StripeResponse;
import com.stripe.net.StripeResponseGetter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;

import java.net.SocketTimeoutException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import com.mannschaft.app.billing.api.BillingPriceProvisionExecutionSessions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 価格改定から SDK の通信境界までの設定と SDK の再試行を検証する。 */
@Isolated
@Execution(ExecutionMode.SAME_THREAD)
class StripePriceRevisionTransportTest {
    private static final UUID REVISION = UUID.fromString("00000000-0000-7000-8000-000000000001");
    private static final UUID BAND = UUID.fromString("00000000-0000-7000-8000-000000000002");
    private static final String PRODUCT = "{\"id\":\"prod_test\",\"object\":\"product\",\"metadata\":{}}";
    private static final String PRICE = "{\"id\":\"price_test\",\"object\":\"price\",\"product\":\"prod_test\",\"unit_amount\":100,\"currency\":\"jpy\",\"recurring\":{\"interval\":\"month\",\"interval_count\":1},\"metadata\":{}}";
    private final FakeHttpClient http = new FakeHttpClient();
    private final StripeBillingPriceProvisionGateway gateway = new StripeBillingPriceProvisionGateway(new StripePaymentProviderImpl());
    private StripeResponseGetter previousGetter;
    private String previousKey;
    private int previousRetries;

    @BeforeEach
    void setUp() {
        previousGetter = ApiResource.getGlobalResponseGetter();
        previousKey = Stripe.apiKey;
        previousRetries = Stripe.getMaxNetworkRetries();
        Stripe.apiKey = "sk_test_synthetic";
        Stripe.setMaxNetworkRetries(0);
        ApiResource.setGlobalResponseGetter(new LiveStripeResponseGetter(http));
    }

    @AfterEach
    void restore() {
        ApiResource.setGlobalResponseGetter(previousGetter);
        Stripe.apiKey = previousKey;
        Stripe.setMaxNetworkRetries(previousRetries);
    }

    @Test
    void Product作成と競合後取得の双方に制限を適用する() {
        http.respond(400, "{\"error\":{\"type\":\"invalid_request_error\",\"code\":\"resource_already_exists\",\"message\":\"exists\"}}");
        http.respond(200, PRODUCT);
        assertThat(gateway.resolveOrCreateProduct(productCommand()).newlyCreated()).isFalse();
        assertThat(http.requests).hasSize(2);
        assertThat(http.requests.get(0).options().getIdempotencyKey()).isEqualTo("product-key");
        assertThat(http.requests.get(1).options().getIdempotencyKey()).isNull();
        assertLimits(http.requests);
    }

    @Test
    void Price作成と検索および検索後Product取得に制限を適用する() {
        http.respond(200, PRICE);
        http.respond(200, "{\"object\":\"search_result\",\"data\":[" + PRICE + "]}");
        http.respond(200, PRODUCT);
        assertThat(gateway.createPrice(priceCommand()).stripePriceId()).isEqualTo("price_test");
        assertThat(gateway.findPriceByMetadata(REVISION, BAND)).isPresent();
        assertThat(http.requests).hasSize(3);
        assertThat(http.requests.get(0).options().getIdempotencyKey()).isEqualTo("price-key");
        assertThat(http.requests.get(1).options().getIdempotencyKey()).isNull();
        assertThat(http.requests.get(2).options().getIdempotencyKey()).isNull();
        assertLimits(http.requests);
    }

    @Test
    void Product作成競合後に所有権を失ったらretrieveを送らない() {
        http.respond(400, "{\"error\":{\"type\":\"invalid_request_error\",\"code\":\"resource_already_exists\",\"message\":\"exists\"}}");
        AtomicInteger checks = new AtomicInteger();
        var owned = gateway.withOwnershipCheck(() -> {
            if (checks.incrementAndGet() == 2) {
                throw new BillingPriceProvisionExecutionSessions.OwnershipLostException(null);
            }
        });

        assertThatThrownBy(() -> owned.resolveOrCreateProduct(productCommand()))
                .isInstanceOf(BillingPriceProvisionExecutionSessions.OwnershipLostException.class);
        assertThat(http.requests).hasSize(1);
        assertLimits(http.requests);
    }

    @Test
    void Price検索後に所有権を失ったらProduct取得を送らない() {
        http.respond(200, "{\"object\":\"search_result\",\"data\":[" + PRICE + "]}");
        AtomicInteger checks = new AtomicInteger();
        var owned = gateway.withOwnershipCheck(() -> {
            if (checks.incrementAndGet() == 2) {
                throw new BillingPriceProvisionExecutionSessions.OwnershipLostException(null);
            }
        });

        assertThatThrownBy(() -> owned.findPriceByMetadata(REVISION, BAND))
                .isInstanceOf(BillingPriceProvisionExecutionSessions.OwnershipLostException.class);
        assertThat(http.requests).hasSize(1);
        assertLimits(http.requests);
    }

    @Test
    void 応答喪失後は同じキーと内容で一回再試行する() {
        http.failConnection();
        http.respond(200, PRICE);
        assertThat(gateway.createPrice(priceCommand()).stripePriceId()).isEqualTo("price_test");
        assertThat(http.requests).hasSize(2);
        assertThat(http.requests.get(0).options().getIdempotencyKey()).isEqualTo("price-key");
        assertThat(http.requests.get(1).options().getIdempotencyKey()).isEqualTo("price-key");
        assertThat(http.requests.get(1).params()).isEqualTo(http.requests.get(0).params());
        assertLimits(http.requests);
    }

    @Test
    void Product作成の応答喪失後も同じキーと内容で再試行する() {
        http.failConnection();
        http.respond(200, PRODUCT);
        assertThat(gateway.resolveOrCreateProduct(productCommand()).newlyCreated()).isTrue();
        assertThat(http.requests).hasSize(2);
        assertThat(http.requests.get(0).options().getIdempotencyKey()).isEqualTo("product-key");
        assertThat(http.requests.get(1).options().getIdempotencyKey()).isEqualTo("product-key");
        assertThat(http.requests.get(1).params()).isEqualTo(http.requests.get(0).params());
        assertLimits(http.requests);
    }

    @Test
    void 空検索では検索だけに制限を適用する() {
        http.respond(200, "{\"object\":\"search_result\",\"data\":[]}");
        assertThat(gateway.findPriceByMetadata(REVISION, BAND)).isEmpty();
        assertThat(http.requests).hasSize(1);
        assertLimits(http.requests);
    }

    @Test
    void 通信失敗が続いても再試行は一回で止まる() {
        http.failConnection();
        http.failConnection();
        http.failConnection();
        assertThatThrownBy(() -> gateway.createPrice(priceCommand()))
                .isInstanceOf(BusinessException.class)
                .extracting(error -> ((BusinessException) error).getErrorCode())
                .isEqualTo(PaymentErrorCode.STRIPE_API_ERROR);
        assertThat(http.requests).hasSize(2);
    }

    @Test
    void 恒久的な入力エラーと認証エラーは再試行しない() {
        for (int status : List.of(400, 401)) {
            http.respond(status, "{\"error\":{\"type\":\"invalid_request_error\",\"message\":\"invalid\"}}");
            assertThatThrownBy(() -> gateway.createPrice(priceCommand()))
                .isInstanceOf(BusinessException.class)
                .extracting(error -> ((BusinessException) error).getErrorCode())
                .isEqualTo(PaymentErrorCode.STRIPE_API_ERROR);
        }
        assertThat(http.requests).hasSize(2);
    }

    @Test
    void Stripeの再試行抑止ヘッダーを尊重する() {
        http.responses.add(new StripeResponse(500, HttpHeaders.of(Map.of("Stripe-Should-Retry", List.of("false"))),
                "{\"error\":{\"type\":\"api_error\",\"message\":\"failed\"}}"));
        assertThatThrownBy(() -> gateway.createPrice(priceCommand()))
                .isInstanceOf(BusinessException.class)
                .extracting(error -> ((BusinessException) error).getErrorCode())
                .isEqualTo(PaymentErrorCode.STRIPE_API_ERROR);
        assertThat(http.requests).hasSize(1);
    }

    @Test
    void 通常のProvider操作には価格改定専用設定を波及させない() {
        http.respond(200, PRODUCT);
        new StripePaymentProviderImpl().createProduct("ordinary", 1L);
        assertThat(http.requests).hasSize(1);
        assertThat(http.requests.get(0).options().getMaxNetworkRetries()).isEqualTo(0);
        assertThat(http.requests.get(0).options().getConnectTimeout()).isEqualTo(Stripe.getConnectTimeout());
        assertThat(http.requests.get(0).options().getReadTimeout()).isEqualTo(Stripe.getReadTimeout());
    }

    private static void assertLimits(List<StripeRequest> requests) {
        for (StripeRequest request : requests) {
            assertThat(request.options().getConnectTimeout()).as(request.url().toString()).isEqualTo(8000);
            assertThat(request.options().getReadTimeout()).as(request.url().toString()).isEqualTo(8000);
            assertThat(request.options().getMaxNetworkRetries()).as(request.url().toString()).isEqualTo(1);
        }
    }

    private static BillingPriceProvisionGateway.ProductResolutionCommand productCommand() {
        return new BillingPriceProvisionGateway.ProductResolutionCommand(BillingProductKind.PLAN, "FULL", null, "prod_test", "product-key");
    }

    private static BillingPriceProvisionGateway.PriceCreationCommand priceCommand() {
        return new BillingPriceProvisionGateway.PriceCreationCommand(REVISION, BAND, "prod_test", 100, "jpy", "month", 1, "EXCLUSIVE", Map.of("revisionId", REVISION.toString()), "price-key");
    }

    private static class FakeHttpClient extends HttpClient {
        private final List<StripeRequest> requests = new ArrayList<>();
        private final ArrayDeque<Object> responses = new ArrayDeque<>();

        void respond(int status, String body) {
            responses.add(new StripeResponse(status, HttpHeaders.of(Map.of()), body));
        }

        void failConnection() {
            responses.add(new ApiConnectionException("synthetic connection loss", new SocketTimeoutException("synthetic timeout")));
        }

        @Override
        public StripeResponse request(StripeRequest request) throws StripeException {
            requests.add(request);
            Object response = responses.remove();
            if (response instanceof StripeException exception) {
                throw exception;
            }
            return (StripeResponse) response;
        }
    }
}
