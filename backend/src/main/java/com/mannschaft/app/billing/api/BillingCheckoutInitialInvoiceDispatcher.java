package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.billing.invoice.StripeBillingPayloadParser;
import com.mannschaft.app.billing.invoice.StripeInvoiceRetriever;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 初回一回払い invoice 専用。既存サブスク Webhook に混ぜず、署名検証後に Stripe から正本を再取得する。 */
@Service
@RequiredArgsConstructor
public class BillingCheckoutInitialInvoiceDispatcher {
    private final StripePaymentProvider stripe;
    private final StripeBillingPayloadParser parser;
    private final StripeInvoiceRetriever invoices;
    private final BillingCheckoutInitialInvoiceTransactionService transaction;
    private final ObjectMapper mapper;

    /** 未接続 WIP。metadata が示す本方式の invoice 以外は false で他ドメインへ委ねる。 */
    public boolean handle(String payload, String signature) {
        var verified = stripe.constructEvent(payload, signature);
        if (verified.type() == null || !verified.type().startsWith("invoice.")) return false;
        try {
            JsonNode root = mapper.readTree(payload);
            JsonNode object = root.path("data").path("object");
            JsonNode metadata = object.path("metadata");
            if (!metadata.hasNonNull("billingCheckoutAttemptId")) return false;
            if (!"invoice".equals(object.path("object").asText()) || !root.path("livemode").isBoolean()) {
                throw new StripeWebhookRetryableException("初回請求の署名イベントを確認できません");
            }
            // 初回一回払い invoice は subscription を持たない。未払いの先着イベントを旧投影へ流さない。
            if ("invoice.created".equals(verified.type()) || "invoice.finalized".equals(verified.type())) return true;
            if (!"invoice.paid".equals(verified.type())) throw new StripeWebhookRetryableException("初回 invoice の未対応イベントです");
            UUID attemptId = UUID.fromString(metadata.path("billingCheckoutAttemptId").asText());
            String invoiceId = object.path("id").asText("");
            if (invoiceId.isBlank()) throw new StripeWebhookRetryableException("初回 invoice ID がありません");
            var envelope = parser.parseEnvelope(payload).orElseThrow(
                    () -> new StripeWebhookRetryableException("Webhook 封筒を検証できません"));
            if (!"invoice.paid".equals(envelope.type()) || envelope.eventId() == null
                    || envelope.eventId().isBlank() || envelope.createdEpochSec() <= 0) {
                throw new StripeWebhookRetryableException("Webhook 封筒が不正です");
            }
            // Stripe I/O は DB 行をロックする前に行う。部分明細や取得失敗は投影しない。
            var invoice = invoices.retrieve(invoiceId).orElseThrow(
                    () -> new StripeWebhookRetryableException("Stripe invoice を再取得できません"));
            if (!invoiceId.equals(invoice.id())) {
                throw new StripeWebhookRetryableException("再取得した初回 invoice が署名イベントと一致しません");
            }
            return transaction.project(attemptId, metadata.path("billingContractId").asText(""),
                    envelope, payload, invoice);
        } catch (JsonProcessingException | IllegalArgumentException e) {
            throw new StripeWebhookRetryableException("初回 invoice の参照を解釈できません", e);
        }
    }
}
