package com.mannschaft.app.payment.stripe;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.PaymentErrorCode;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.SetupIntentInfo;
import com.stripe.exception.StripeException;
import com.stripe.model.Customer;
import com.stripe.model.PaymentMethod;
import com.stripe.model.SetupIntent;
import com.stripe.net.RequestOptions;
import com.stripe.param.CustomerCreateParams;
import com.stripe.param.SetupIntentCreateParams;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/** 契約専用のStripe Customerと、支払いを起こさないカード登録だけを扱う。 */
@Component
@Slf4j
public class StripeBillingCardSetup {
    public static final String REGISTRATION_METADATA = "billingHandoverCardAttemptId";

    public record VerifiedCard(String paymentMethodId, String brand, String last4) { }

    public String createCustomer(UUID registrationId) {
        try {
            var customer = Customer.create(CustomerCreateParams.builder()
                    .putMetadata(REGISTRATION_METADATA, registrationId.toString())
                    .build(), options("billing-handover-card-customer-" + registrationId));
            if (!isOwnedCustomer(customer, customer.getId(), registrationId)) {
                throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
            }
            return customer.getId();
        } catch (StripeException failure) {
            throw providerError("customer-create", failure);
        }
    }

    public boolean ownsDedicatedCustomer(String customerId, UUID registrationId) {
        try {
            return isOwnedCustomer(Customer.retrieve(customerId, options(null)), customerId, registrationId);
        } catch (StripeException failure) {
            throw providerError("customer-inspect", failure);
        }
    }

    public SetupIntentInfo create(String customerId, UUID registrationId) {
        try {
            var intent = SetupIntent.create(SetupIntentCreateParams.builder()
                    .setCustomer(customerId)
                    .setUsage(SetupIntentCreateParams.Usage.OFF_SESSION)
                    .addPaymentMethodType("card")
                    .putMetadata(REGISTRATION_METADATA, registrationId.toString())
                    .build(), options("billing-card-setup-" + registrationId));
            return describe(intent, intent.getId(), customerId, registrationId);
        } catch (StripeException failure) {
            throw providerError("setup-create", failure);
        }
    }

    public SetupIntentInfo resume(String setupIntentId, String customerId, UUID registrationId) {
        try {
            return describe(SetupIntent.retrieve(setupIntentId, options(null)), setupIntentId, customerId, registrationId);
        } catch (StripeException failure) {
            throw providerError("setup-inspect", failure);
        }
    }

    public Optional<VerifiedCard> confirm(String setupIntentId, String customerId, UUID registrationId) {
        try {
            var intent = SetupIntent.retrieve(setupIntentId, options(null));
            if (!isOwnedSetup(intent, setupIntentId, customerId, registrationId) || !"succeeded".equals(intent.getStatus())
                    || !hasValue(intent.getPaymentMethod())) {
                return Optional.empty();
            }
            var method = PaymentMethod.retrieve(intent.getPaymentMethod(), options(null));
            var card = method.getCard();
            if (!intent.getPaymentMethod().equals(method.getId()) || !customerId.equals(method.getCustomer())
                    || !"card".equals(method.getType()) || card == null || !hasValue(card.getBrand())
                    || card.getLast4() == null || !card.getLast4().matches("[0-9]{4}")) {
                return Optional.empty();
            }
            return Optional.of(new VerifiedCard(method.getId(), card.getBrand(), card.getLast4()));
        } catch (StripeException failure) {
            throw providerError("method-inspect", failure);
        }
    }

    private static SetupIntentInfo describe(SetupIntent intent, String intentId, String customerId, UUID registrationId) {
        if (!isOwnedSetup(intent, intentId, customerId, registrationId) || !hasValue(intent.getClientSecret())) {
            throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
        }
        return new SetupIntentInfo(intent.getId(), intent.getClientSecret(), intent.getStatus());
    }

    private static boolean isOwnedSetup(SetupIntent intent, String intentId, String customerId, UUID registrationId) {
        return hasValue(intentId) && intentId.equals(intent.getId()) && customerId.equals(intent.getCustomer())
                && "off_session".equals(intent.getUsage()) && ownedMetadata(intent.getMetadata(), registrationId);
    }

    private static boolean isOwnedCustomer(Customer customer, String customerId, UUID registrationId) {
        return hasValue(customerId) && customerId.equals(customer.getId()) && !Boolean.TRUE.equals(customer.getDeleted())
                && ownedMetadata(customer.getMetadata(), registrationId);
    }

    private static boolean ownedMetadata(Map<String, String> metadata, UUID registrationId) {
        return metadata != null && registrationId.toString().equals(metadata.get(REGISTRATION_METADATA));
    }

    private static boolean hasValue(String value) {
        return value != null && !value.isBlank();
    }

    private static RequestOptions options(String idempotencyKey) {
        var options = RequestOptions.builder().setConnectTimeout(5_000).setReadTimeout(5_000).setMaxNetworkRetries(0);
        if (idempotencyKey != null) options.setIdempotencyKey(idempotencyKey);
        return options.build();
    }

    private BusinessException providerError(String operation, StripeException failure) {
        // Stripeの例外本文にはカード登録用のシークレットが含まれ得る。
        log.warn("Stripe billing card setup API failed: operation={}, status={}", operation, failure.getStatusCode());
        return new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
    }
}
