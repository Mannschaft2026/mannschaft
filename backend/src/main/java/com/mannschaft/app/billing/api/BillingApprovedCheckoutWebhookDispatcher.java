package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.billing.invoice.StripeBillingPayloadParser;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.stripe.exception.StripeException;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 署名付き Checkout 完了から Stripe 正本を取得し、保存済み試行に証拠を渡す。未公開。 */
@Service
@RequiredArgsConstructor
public class BillingApprovedCheckoutWebhookDispatcher {
    private final StripePaymentProvider signature;
    private final BillingApprovedCheckoutStripeGateway stripe;
    private final BillingCheckoutAttemptTransactionService transactions;
    private final BillingCheckoutScheduleFlow schedules;
    private final StripeBillingPayloadParser parser;
    private final ObjectMapper mapper;

    public boolean handle(String payload, String signatureHeader) {
        var verified = signature.constructEvent(payload, signatureHeader);
        if (!"checkout.session.completed".equals(verified.type())) return false;
        try {
            var root = mapper.readTree(payload);
            var object = root.path("data").path("object");
            if (!object.path("metadata").hasNonNull("billingCheckoutAttemptId")) return false;
            var envelope = parser.parseEnvelope(payload).orElseThrow(() -> retry("event envelope missing"));
            if (!root.path("livemode").isBoolean() || !"checkout.session.completed".equals(envelope.type())
                    || blank(envelope.eventId()) || envelope.createdEpochSec() <= 0
                    || !"checkout.session".equals(object.path("object").asText())
                    || blank(verified.sessionId()) || !verified.sessionId().equals(object.path("id").asText())) throw retry("event identity mismatch");
            UUID attempt = UUID.fromString(object.path("metadata").path("billingCheckoutAttemptId").asText());
            Map<String,String> signedMetadata = mapper.convertValue(object.path("metadata"), new TypeReference<Map<String,String>>() { });
            var session = stripe.retrieveCheckout(verified.sessionId());
            if (session == null || !verified.sessionId().equals(session.getId())
                    || !Objects.equals(envelope.livemode(), session.getLivemode())
                    || !Objects.equals(signedMetadata, session.getMetadata())) throw retry("session identity mismatch");
            String intentId, status, customer, usage, currency, methodId; Long amount; Map<String,String> intentMetadata;
            if ("payment".equals(session.getMode())) {
                intentId = session.getPaymentIntent();
                if (blank(intentId) || session.getSetupIntent() != null) throw retry("payment intent missing");
                var intent = stripe.retrievePaymentIntent(intentId);
                if (intent == null || !intentId.equals(intent.getId()) || !Objects.equals(envelope.livemode(), intent.getLivemode())) throw retry("payment intent mismatch");
                status = intent.getStatus(); customer = intent.getCustomer(); usage = intent.getSetupFutureUsage();
                currency = intent.getCurrency(); amount = intent.getAmountReceived(); methodId = intent.getPaymentMethod(); intentMetadata = intent.getMetadata();
            } else if ("setup".equals(session.getMode())) {
                intentId = session.getSetupIntent();
                if (blank(intentId) || session.getPaymentIntent() != null) throw retry("setup intent missing");
                var intent = stripe.retrieveSetupIntent(intentId);
                if (intent == null || !intentId.equals(intent.getId()) || !Objects.equals(envelope.livemode(), intent.getLivemode())) throw retry("setup intent mismatch");
                status = intent.getStatus(); customer = intent.getCustomer(); usage = intent.getUsage();
                currency = null; amount = null; methodId = intent.getPaymentMethod(); intentMetadata = intent.getMetadata();
            } else throw retry("unsupported checkout mode");
            if (blank(methodId) || !Objects.equals(signedMetadata, intentMetadata)) throw retry("intent metadata or payment method mismatch");
            var method = stripe.retrievePaymentMethod(methodId);
            if (method == null || !methodId.equals(method.getId()) || !Objects.equals(envelope.livemode(), method.getLivemode())) throw retry("payment method mismatch");
            transactions.acceptVerifiedCheckout(attempt, new BillingCheckoutAttemptTransactionService.VerifiedCheckoutEvidence(
                    envelope.eventId(), envelope.livemode(), session.getId(), session.getStatus(), session.getMode(), session.getPaymentStatus(),
                    session.getCustomer(), session.getCurrency(), session.getAmountTotal(), intentId, status, customer, usage,
                    currency, amount, session.getInvoice(), session.getMetadata(), intentMetadata, methodId, method.getCustomer()));
            schedules.schedule(attempt);
            return true;
        } catch (StripeWebhookRetryableException e) {
            throw e;
        } catch (JsonProcessingException | StripeException | IllegalArgumentException e) {
            throw new StripeWebhookRetryableException("Checkout の Stripe 正本を確認できません", e);
        } catch (RuntimeException e) {
            throw new StripeWebhookRetryableException("Checkout と決済試行を照合できません", e);
        }
    }
    private boolean blank(String s) { return s == null || s.isBlank(); }
    private StripeWebhookRetryableException retry(String message) { return new StripeWebhookRetryableException(message); }
}
