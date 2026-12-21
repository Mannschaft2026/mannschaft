package com.mannschaft.app.billing;
import com.mannschaft.app.payment.stripe.StripePaymentProviderImpl;
import com.stripe.Stripe;
import com.stripe.exception.*;
import com.stripe.net.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.parallel.Isolated;
import java.net.SocketTimeoutException;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
@Isolated class StripeBillingPriceObservationGatewayTest {
    private final FakeHttp http = new FakeHttp();
    private final BillingPriceObservationGateway gateway = new StripeBillingPriceObservationGateway(new StripePaymentProviderImpl());
    private StripeResponseGetter previous; private String key; private int retries;
    @BeforeEach void setup() { previous = ApiResource.getGlobalResponseGetter(); key = Stripe.apiKey; retries = Stripe.getMaxNetworkRetries(); Stripe.apiKey = "sk_test_synthetic"; Stripe.setMaxNetworkRetries(0); ApiResource.setGlobalResponseGetter(new LiveStripeResponseGetter(http)); }
    @AfterEach void restore() { ApiResource.setGlobalResponseGetter(previous); Stripe.apiKey = key; Stripe.setMaxNetworkRetries(retries); }
    private String payload(String data, String more, String extra) { return "{\"id\":\"sub_1\",\"object\":\"subscription\",\"status\":\"active\",\"customer\":\"cus_1\",\"items\":{\"object\":\"list\",\"data\":["+data+"],\"has_more\":"+more+"},"+extra+"}"; }
    private static final String ITEM="{\"id\":\"si_1\",\"object\":\"subscription_item\",\"price\":{\"id\":\"price_1\",\"object\":\"price\",\"unit_amount_decimal\":\"100.50\",\"currency\":\"jpy\"}}";
    @Test void completeSingleItem() { http.body=payload(ITEM,"false","\"pending_update\":null,\"schedule\":null"); var r=gateway.observe("sub_1"); assertThat(r.subscriptionRef()).isEqualTo("sub_1"); assertThat(r.customerRef()).isEqualTo("cus_1"); assertThat(r.itemsComplete()).isTrue(); assertThat(r.items()).singleElement().satisfies(i->{assertThat(i.priceRef()).isEqualTo("price_1"); assertThat(i.unitAmountDecimal()).isEqualByComparingTo("100.50"); assertThat(i.currency()).isEqualTo("jpy");}); assertThat(r.pendingChange()).isEqualTo(BillingPriceObservationGateway.PendingChange.NO); assertThat(http.calls).isEqualTo(1); assertThat(http.last.options().getConnectTimeout()).isEqualTo(8000); assertThat(http.last.options().getReadTimeout()).isEqualTo(8000); assertThat(http.last.options().getMaxNetworkRetries()).isEqualTo(1); }
    @Test void incompleteAndPending() { http.body=payload(ITEM,"true","\"pending_update\":null,\"schedule\":null"); assertThat(gateway.observe("sub_1").itemsComplete()).isFalse(); http.body=payload("{}","false","\"pending_update\":null"); var r=gateway.observe("sub_1"); assertThat(r.itemsComplete()).isFalse(); assertThat(r.pendingChange()).isEqualTo(BillingPriceObservationGateway.PendingChange.UNKNOWN); }
    @Test void emptyMultipleAndPending() { http.body=payload("","false","\"pending_update\":null,\"schedule\":null"); assertThat(gateway.observe("sub_1").items()).isEmpty(); http.body=payload(ITEM+","+ITEM,"false","\"pending_update\":{},\"schedule\":null"); var r=gateway.observe("sub_1"); assertThat(r.items()).hasSize(2); assertThat(r.pendingChange()).isEqualTo(BillingPriceObservationGateway.PendingChange.YES); }
    @Test void scheduleAndMissingListMetadata() {
        http.body=payload(ITEM,"false","\"pending_update\":null,\"schedule\":\"sub_sched_1\"");
        assertThat(gateway.observe("sub_1").pendingChange()).isEqualTo(BillingPriceObservationGateway.PendingChange.YES);
        http.body="{\"id\":\"sub_1\",\"object\":\"subscription\",\"status\":\"active\",\"customer\":\"cus_1\",\"items\":{\"object\":\"list\",\"data\":["+ITEM+"]},\"pending_update\":null,\"schedule\":null}";
        assertThat(gateway.observe("sub_1").itemsComplete()).isFalse();
    }
    @Test void missingOrEndedStatusIsIncomplete() {
        http.body=payload(ITEM,"false","\"pending_update\":null,\"schedule\":null").replace("\"status\":\"active\",", "");
        assertThat(gateway.observe("sub_1").itemsComplete()).isFalse();
        http.body=payload(ITEM,"false","\"pending_update\":null,\"schedule\":null").replace("\"active\"", "\"canceled\"");
        assertThat(gateway.observe("sub_1").itemsComplete()).isFalse();
        http.body=payload(ITEM,"false","\"pending_update\":null,\"schedule\":null").replace("\"active\"", "\"incomplete_expired\"");
        assertThat(gateway.observe("sub_1").itemsComplete()).isFalse();
        http.body=payload(ITEM,"false","\"pending_update\":null,\"schedule\":null").replace("\"active\"", "\"future_status\"");
        assertThat(gateway.observe("sub_1").itemsComplete()).isFalse();
    }
    @Test void timeout() { http.timeout=true; assertThatThrownBy(()->gateway.observe("sub_1")).isInstanceOf(RuntimeException.class); }
    private static class FakeHttp extends HttpClient { String body; boolean timeout; int calls; StripeRequest last; @Override public StripeResponse request(StripeRequest r) throws StripeException { calls++; last=r; if(timeout) throw new ApiConnectionException("timeout",new SocketTimeoutException()); return new StripeResponse(200,HttpHeaders.of(Map.of()),body); } }
}
