package com.mannschaft.app.payment.stripe;

import com.stripe.model.Customer;
import com.stripe.model.PaymentMethod;
import com.stripe.model.SetupIntent;
import com.stripe.net.RequestOptions;
import com.stripe.param.CustomerCreateParams;
import com.stripe.param.SetupIntentCreateParams;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockStatic;

class StripeBillingCardSetupTest {
    private static final UUID REGISTRATION = UUID.randomUUID();
    private static final String CUSTOMER = "cus_dedicated";
    private static final String INTENT = "seti_registered";
    private static final Map<String, String> METADATA = Map.of(
            StripeBillingCardSetup.REGISTRATION_METADATA, REGISTRATION.toString());
    private final StripeBillingCardSetup gateway = new StripeBillingCardSetup();

    @Test
    void Stripe顧客と無課金のカード専用SetupIntentに同じ試行を刻む() {
        try (var customers = mockStatic(Customer.class); var intents = mockStatic(SetupIntent.class)) {
            customers.when(() -> Customer.create(any(CustomerCreateParams.class), any(RequestOptions.class)))
                    .thenAnswer(call -> {
                        CustomerCreateParams params = call.getArgument(0);
                        RequestOptions options = call.getArgument(1);
                        assertThat(params.getMetadata()).isEqualTo(METADATA);
                        assertThat(params.getEmail()).isNull();
                        assertThat(options.getIdempotencyKey()).isEqualTo("billing-handover-card-customer-" + REGISTRATION);
                        var customer = new Customer();
                        customer.setId(CUSTOMER);
                        customer.setMetadata(METADATA);
                        return customer;
                    });
            intents.when(() -> SetupIntent.create(any(SetupIntentCreateParams.class), any(RequestOptions.class)))
                    .thenAnswer(call -> {
                        SetupIntentCreateParams params = call.getArgument(0);
                        RequestOptions options = call.getArgument(1);
                        assertThat(params.getCustomer()).isEqualTo(CUSTOMER);
                        assertThat(params.getUsage()).isEqualTo(SetupIntentCreateParams.Usage.OFF_SESSION);
                        assertThat(params.getPaymentMethodTypes()).isEqualTo(List.of("card"));
                        assertThat(params.getMetadata()).isEqualTo(METADATA);
                        assertThat(options.getIdempotencyKey()).isEqualTo("billing-card-setup-" + REGISTRATION);
                        return completedIntent(METADATA);
                    });

            assertThat(gateway.createCustomer(REGISTRATION)).isEqualTo(CUSTOMER);
            assertThat(gateway.create(CUSTOMER, REGISTRATION).setupIntentId()).isEqualTo(INTENT);
        }
    }

    @Test
    void Stripe上の試行が一致しない場合はカード照会を行わない() {
        try (var intents = mockStatic(SetupIntent.class); var methods = mockStatic(PaymentMethod.class)) {
            intents.when(() -> SetupIntent.retrieve(eq(INTENT), any(RequestOptions.class)))
                    .thenReturn(completedIntent(Map.of()));

            assertThat(gateway.confirm(INTENT, CUSTOMER, REGISTRATION)).isEmpty();
            methods.verifyNoInteractions();
        }
    }

    @Test
    void SetupIntentが成功しても同じ顧客に登録したカードだけを返す() {
        try (var intents = mockStatic(SetupIntent.class); var methods = mockStatic(PaymentMethod.class)) {
            intents.when(() -> SetupIntent.retrieve(eq(INTENT), any(RequestOptions.class)))
                    .thenReturn(completedIntent(METADATA));
            methods.when(() -> PaymentMethod.retrieve(eq("pm_confirmed"), any(RequestOptions.class)))
                    .thenReturn(card("cus_other"), card(CUSTOMER));

            assertThat(gateway.confirm(INTENT, CUSTOMER, REGISTRATION)).isEmpty();
            assertThat(gateway.confirm(INTENT, CUSTOMER, REGISTRATION))
                    .contains(new StripeBillingCardSetup.VerifiedCard("pm_confirmed", "visa", "4242"));
        }
    }

    private SetupIntent completedIntent(Map<String, String> metadata) {
        var intent = new SetupIntent();
        intent.setId(INTENT);
        intent.setClientSecret("secret");
        intent.setCustomer(CUSTOMER);
        intent.setPaymentMethod("pm_confirmed");
        intent.setUsage("off_session");
        intent.setStatus("succeeded");
        intent.setMetadata(metadata);
        return intent;
    }

    private PaymentMethod card(String customerId) {
        var method = new PaymentMethod();
        method.setId("pm_confirmed");
        method.setCustomer(customerId);
        method.setType("card");
        var card = new PaymentMethod.Card();
        card.setBrand("visa");
        card.setLast4("4242");
        method.setCard(card);
        return method;
    }
}
