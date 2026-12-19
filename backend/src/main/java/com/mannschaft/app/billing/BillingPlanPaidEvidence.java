package com.mannschaft.app.billing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import java.util.Objects;

/** 未配線。署名を既存の Stripe webhook 検証器で検証してからのみ invoice を解釈する。 */
final class BillingPlanPaidEvidence {
    interface IntentReader { Intent read(String intentId); }
    record Intent(String id, String invoice, String customer, String method, String methodType,
                  String status, Long amount, String currency) { }
    static IntentReader stripeReader(StripePaymentProvider stripe) {
        return id -> stripe.retrieveCapturedCardPayment(id)
                .map(p -> new Intent(p.intent(), p.invoice(), p.customer(), p.paymentMethod(), "card", "succeeded", p.amount(), p.currency()))
                .orElse(null);
    }
    enum Result { RECORDED, REPLAY, REJECTED }
    private final StripePaymentProvider stripe;
    private final IntentReader intents;
    private final BillingPlanCompensationStore store;
    private final ObjectMapper json;
    BillingPlanPaidEvidence(StripePaymentProvider stripe, IntentReader intents,
                            BillingPlanCompensationStore store, ObjectMapper json) {
        this.stripe = stripe; this.intents = intents; this.store = store; this.json = json;
    }

    Result accept(String payload, String signature) throws Exception {
        var event = stripe.constructInvoiceEvent(payload, signature); // 署名不正は例外
        return acceptVerified(event, json.readTree(payload).path("data").path("object"));
    }

    Result acceptVerified(StripePaymentProvider.InvoiceWebhookEventInfo event, JsonNode node) {
        if (event == null || !"invoice.paid".equals(event.type()) || blank(event.eventId())) return Result.REJECTED;
        String id = text(node.path("metadata"), "billingOperationId");
        String contract = text(node.path("metadata"), "billingContractId");
        String invoice = text(node, "id"), customer = text(node, "customer");
        String sub = text(node.path("metadata"), StripePaymentProvider.BILLING_MANUAL_INVOICE_SUBSCRIPTION_METADATA);
        String intentId = text(node, "payment_intent"), currency = text(node, "currency");
        JsonNode amountNode = node.path("amount_paid");
        if (blank(id) || blank(contract) || blank(invoice) || blank(customer) || blank(sub) || blank(intentId)
                || blank(currency) || !amountNode.isIntegralNumber() || !amountNode.canConvertToLong()
                || amountNode.longValue() <= 0 || !"invoice".equals(text(node,"object"))
                || !"paid".equals(text(node,"status")) || !"manual".equals(text(node,"billing_reason"))
                || !Objects.equals(invoice, event.invoiceId()) || !Objects.equals(intentId, event.paymentIntentId())
                || text(node, "subscription") != null || event.subscriptionId() != null
                || !"paid".equals(event.invoiceStatus()) || !"manual".equals(event.billingReason())
                || !Objects.equals(amountNode.longValue(), event.amountPaidMinor())) return Result.REJECTED;
        Intent intent = intents.read(intentId);
        if (intent == null || !Objects.equals(intentId, intent.id()) || !Objects.equals(invoice, intent.invoice())
                || !Objects.equals(customer, intent.customer()) || blank(intent.method()) || !"card".equals(intent.methodType())
                || !"succeeded".equals(intent.status()) || !Objects.equals(amountNode.longValue(), intent.amount())
                || intent.currency() == null || !currency.equalsIgnoreCase(intent.currency())) return Result.REJECTED;
        String upper = currency.toUpperCase(java.util.Locale.ROOT);
        if (store.recordPaid(id, event.eventId(), contract, customer, sub, invoice, intentId, intent.method(), amountNode.longValue(), upper)) return Result.RECORDED;
        return store.recordedPaidMatches(id, event.eventId(), contract, customer, sub, invoice, intentId, intent.method(), amountNode.longValue(), upper)
                ? Result.REPLAY : Result.REJECTED;
    }
    private static boolean blank(String s) { return s == null || s.isBlank(); }
    private static String text(JsonNode n, String field) { var v = n.path(field); return v.isTextual() ? v.textValue() : null; }
}
