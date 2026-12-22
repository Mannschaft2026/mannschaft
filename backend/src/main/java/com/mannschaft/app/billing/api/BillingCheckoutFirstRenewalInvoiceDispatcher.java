package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.billing.BillingContractRepository;
import com.mannschaft.app.billing.BillingSubscriptionWebhookService;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

/**
 * 翌月開始の最初の支払済み請求を、Subscription の紐付け確定後に既存の Billing 処理へ渡す。
 * Webhook ルーターから汎用 invoice 処理より先に呼ばれる。
 */
@Service
@RequiredArgsConstructor
public class BillingCheckoutFirstRenewalInvoiceDispatcher {
    private final StripePaymentProvider stripe;
    private final BillingCheckoutAttemptRepository attempts;
    private final BillingContractRepository contracts;
    private final BillingSubscriptionWebhookService billing;
    private final ObjectMapper mapper;

    /** 専用請求が先着した場合は冪等ゲートに入らず、Stripe に同じイベントの再送を求める。 */
    public boolean handle(String payload, String signature) {
        var event = stripe.constructBillingSubscriptionEvent(payload, signature);
        if (!"invoice.paid".equals(event.type())) {
            return false;
        }

        try {
            var root = mapper.readTree(payload);
            var invoice = root.path("data").path("object");
            // Webhook API 2025-02-24.acacia では Subscription のメタデータの写しがここに入る。
            var metadata = invoice.path("subscription_details").path("metadata");
            if (!metadata.has("billingCheckoutAttemptId")
                    || !"subscription_create".equals(invoice.path("billing_reason").asText())) {
                return false;
            }

            String subscriptionId = requiredText(invoice, "subscription");
            String customerId = requiredText(invoice, "customer");
            if (!"invoice".equals(invoice.path("object").asText())
                    || !requiredText(root, "id").equals(event.eventId())
                    || !subscriptionId.equals(event.subscriptionId())
                    || !root.path("livemode").isBoolean()
                    || root.path("livemode").booleanValue() != event.livemode()) {
                throw retry();
            }

            UUID attemptId = UUID.fromString(requiredText(metadata, "billingCheckoutAttemptId"));
            UUID contractId = UUID.fromString(requiredText(metadata, "billingContractId"));
            var attempt = attempts.findById(attemptId).orElseThrow(this::retry);
            if (!contractId.equals(attempt.getContractId())
                    || !customerId.equals(attempt.getStripeCustomerRef())
                    || !Objects.equals(attempt.getStripeLivemode(), event.livemode())
                    || !subscriptionId.equals(attempt.getStripeSubscriptionRef())) {
                throw retry();
            }

            var contract = contracts.findByIdAndDeletedAtIsNull(contractId).orElseThrow(this::retry);
            if (!subscriptionId.equals(contract.getPspSubscriptionRef())
                    || !customerId.equals(contract.getPspCustomerRef())
                    || !billing.handleSubscriptionEventIfBilling(payload, signature)) {
                throw retry();
            }
            return true;
        } catch (JsonProcessingException | IllegalArgumentException | DataAccessException e) {
            throw new StripeWebhookRetryableException("翌月の最初の invoice の配送情報を確認できません", e);
        }
    }

    private String requiredText(JsonNode object, String field) {
        String value = object.path(field).textValue();
        if (value == null || value.isBlank()) {
            throw retry();
        }
        return value;
    }

    private StripeWebhookRetryableException retry() {
        return new StripeWebhookRetryableException("翌月の最初の invoice と承認済み Subscription の紐付けを確認できません");
    }
}
