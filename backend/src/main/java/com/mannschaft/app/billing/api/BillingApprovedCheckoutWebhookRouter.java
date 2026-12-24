package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 新規 Checkout 試行の所有マーカーがある署名通知を既存 Billing 投影より先に扱う。 */
@Service
@RequiredArgsConstructor
public class BillingApprovedCheckoutWebhookRouter {
    private static final String ATTEMPT_MARKER = "billingCheckoutAttemptId";

    private final BillingApprovedCheckoutWebhookDispatcher checkout;
    private final BillingCheckoutInitialInvoiceDispatcher initialInvoice;
    private final BillingCheckoutSubscriptionWebhookDispatcher subscription;
    private final BillingCheckoutFirstRenewalInvoiceDispatcher firstRenewal;
    private final ObjectMapper mapper;

    /** StripeWebhookService が署名検証した原文を読み、所有通知だけを専用照合に渡す。 */
    public boolean handle(String eventType, String payload, String signature) {
        if (eventType == null || (!eventType.startsWith("invoice.")
                && !"checkout.session.completed".equals(eventType)
                && !"customer.subscription.created".equals(eventType))) {
            return false;
        }
        try {
            JsonNode root = mapper.readTree(payload);
            JsonNode object = root.path("data").path("object");
            boolean hasMarker = hasAttemptMarker(object);
            String billingReason = object.path("billing_reason").asText();
            boolean renewal = "invoice.paid".equals(eventType)
                    && ("subscription_create".equals(billingReason) || "subscription_cycle".equals(billingReason))
                    && (hasAttemptMarker(object.path("subscription_details"))
                        || hasAttemptMarker(object.path("parent").path("subscription_details")));
            if (!hasMarker && !renewal) {
                return false;
            }

            if (!eventType.equals(root.path("type").asText())
                    || !root.path("id").isTextual() || root.path("id").textValue().isBlank()
                    || !root.path("livemode").isBoolean()) {
                throw new StripeWebhookRetryableException("Checkout の署名通知の配送情報が一致しません");
            }
            boolean cycle = renewal && "subscription_cycle".equals(billingReason);
            boolean handled = switch (eventType) {
                case "checkout.session.completed" -> checkout.handle(payload, signature);
                case "customer.subscription.created" -> subscription.handle(payload, signature);
                default -> hasMarker && !cycle ? initialInvoice.handle(payload, signature) : firstRenewal.handle(payload, signature);
            };
            if (!handled) {
                throw new StripeWebhookRetryableException("Checkout の署名通知と承認試行を照合できません");
            }
            return !cycle; // 現行期間の入金投影は従来の継続更新ハンドラで行う。
        } catch (StripeWebhookRetryableException e) {
            throw e;
        } catch (JsonProcessingException | RuntimeException e) {
            throw new StripeWebhookRetryableException("Checkout の署名通知を確認できません", e);
        }
    }

    private boolean hasAttemptMarker(JsonNode object) {
        return object.path("metadata").has(ATTEMPT_MARKER);
    }
}
