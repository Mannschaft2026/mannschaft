package com.mannschaft.app.billing.api;

import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.billing.BillingContractRepository;
import com.mannschaft.app.billing.BillingSubscriptionWebhookService;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.InvoiceView;
import com.mannschaft.app.billing.invoice.StripeInvoiceRetriever;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import java.math.BigDecimal;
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
    private final StripeInvoiceRetriever invoices;
    private final ObjectMapper mapper;
    private final BillingCheckoutScheduleFlow schedules;

    /** 専用請求が先着した場合は冪等ゲートに入らず、Stripe に同じイベントの再送を求める。 */
    public boolean handle(String payload, String signature) {
        var event = stripe.constructBillingSubscriptionEvent(payload, signature);
        if (!"invoice.paid".equals(event.type())) {
            return false;
        }

        try {
            var root = mapper.readTree(payload);
            var invoice = root.path("data").path("object");
            // Basil は parent.subscription_details、Acacia は subscription_details に格納する。
            var legacy = invoice.path("subscription_details");
            var parent = invoice.path("parent");
            if (parent.path("subscription_details").path("metadata").has("billingCheckoutAttemptId")
                    && !"subscription_details".equals(parent.path("type").asText())) throw retry();
            var newer = "subscription_details".equals(parent.path("type").asText())
                    ? parent.path("subscription_details") : mapper.missingNode();
            boolean legacyMarked = legacy.path("metadata").has("billingCheckoutAttemptId");
            boolean newerMarked = newer.path("metadata").has("billingCheckoutAttemptId");
            var billingReason = invoice.path("billing_reason").asText();
            boolean cycle = "subscription_cycle".equals(billingReason);
            if (!(legacyMarked || newerMarked) || (!cycle && !"subscription_create".equals(billingReason))) {
                return false;
            }
            if (legacyMarked && newerMarked && !legacy.path("metadata").equals(newer.path("metadata"))) throw retry();
            var details = newerMarked ? newer : legacy;
            var metadata = details.path("metadata");

            String subscriptionId = newerMarked ? requiredText(newer, "subscription") : requiredText(invoice, "subscription");
            String customerId = requiredText(invoice, "customer");
            String invoiceId = requiredText(invoice, "id");
            if (!"invoice".equals(invoice.path("object").asText())
                    || !requiredText(root, "id").equals(event.eventId())
                    || !"invoice.paid".equals(root.path("type").asText())
                    || event.subscriptionId() != null && !subscriptionId.equals(event.subscriptionId())
                    || newerMarked && invoice.hasNonNull("subscription") && !subscriptionId.equals(invoice.path("subscription").asText())
                    || !root.path("livemode").isBoolean()
                    || root.path("livemode").booleanValue() != event.livemode()) {
                throw retry();
            }

            UUID attemptId = UUID.fromString(requiredText(metadata, "billingCheckoutAttemptId"));
            UUID contractId = UUID.fromString(requiredText(metadata, "billingContractId"));
            var attempt = attempts.findById(attemptId).orElseThrow(this::retry);
            if (!contractId.equals(attempt.getContractId())
                    || !customerId.equals(attempt.getStripeCustomerRef())
                    || !Objects.equals(attempt.getStripeLivemode(), event.livemode())) {
                throw retry();
            }
            if (cycle) {
                if (attempt.getStatus() == BillingCheckoutAttemptStatus.SCHEDULE_CREATING
                        && attempt.getStripeSubscriptionRef() == null) {
                    if (!"paid".equals(invoice.path("status").asText())
                            || !"jpy".equalsIgnoreCase(invoice.path("currency").asText())
                            || !invoice.path("amount_paid").isIntegralNumber()
                            || !Objects.equals(attempt.getMonthlyAmount(), invoice.path("amount_paid").longValue())
                            || invoice.path("paid_out_of_band").asBoolean(false)) throw retry();
                    // 有効期限を過ぎた Checkout 通知の再送を待たず、新しい署名付き入金で GET 照合する。
                    schedules.recoverFromPaidRenewal(attemptId, subscriptionId, invoiceId);
                } else if (!subscriptionId.equals(attempt.getStripeSubscriptionRef())) {
                    throw retry();
                }
                return true;
            }
            if (!subscriptionId.equals(attempt.getStripeSubscriptionRef())) throw retry();

            var contract = contracts.findByIdAndDeletedAtIsNull(contractId).orElseThrow(this::retry);
            if (!subscriptionId.equals(contract.getPspSubscriptionRef())
                    || !customerId.equals(contract.getPspCustomerRef())) {
                throw retry();
            }
            InvoiceView official = invoices.retrieve(invoiceId).orElseThrow(this::retry);
            long periodEnd = verifyInvoice(attempt, invoice, official, invoiceId, customerId, subscriptionId);
            if (!billing.handleApprovedFirstRenewal(payload, event, official, contractId, subscriptionId,
                    attempt.getNextStartAt().getEpochSecond(), periodEnd)) throw retry();
            return true;
        } catch (JsonProcessingException | IllegalArgumentException | DataAccessException e) {
            throw new StripeWebhookRetryableException("翌月の最初の invoice の配送情報を確認できません", e);
        }
    }

    private long verifyInvoice(BillingCheckoutAttemptEntity attempt, JsonNode signed, InvoiceView official,
                               String invoiceId, String customerId, String subscriptionId) throws JsonProcessingException {
        if (attempt.getStatus() != BillingCheckoutAttemptStatus.ACTIVE || attempt.getQuoteSnapshot() == null
                || attempt.getMonthlyAmount() == null
                || attempt.getMonthlyAmount() <= 0 || attempt.getNextStartAt() == null
                || attempt.getStripePriceRef() == null || attempt.getStripeScheduleRef() == null
                || attempt.getStripePaymentMethodRef() == null || attempt.getVerifiedCheckoutEventRef() == null
                || !"paid".equals(signed.path("status").asText()) || !"jpy".equalsIgnoreCase(signed.path("currency").asText())
                || !signed.path("amount_paid").isIntegralNumber() || signed.path("amount_paid").asLong() != attempt.getMonthlyAmount()
                || !signed.path("total").isIntegralNumber() || signed.path("total").asLong() != attempt.getMonthlyAmount()
                || !invoiceId.equals(official.id()) || !customerId.equals(official.customerRef())
                || !subscriptionId.equals(official.subscriptionRef()) || !"paid".equals(official.status())
                || !"subscription_create".equals(official.billingReason()) || !"jpy".equalsIgnoreCase(official.currency())
                || official.total() != attempt.getMonthlyAmount() || official.discount() != 0
                || !official.linesComplete() || official.lines() == null || official.lines().size() != 1) throw retry();
        var line = official.lines().get(0);
        var snapshot = mapper.readTree(attempt.getQuoteSnapshot());
        if (snapshot == null) throw retry();
        var monthly = snapshot.path("monthly");
        long expectedStart = attempt.getNextStartAt().getEpochSecond();
        long expectedEnd = attempt.getNextStartAt().atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).plusMonths(1).toEpochSecond();
        if (line == null || line.quantity() == null || !attempt.getStripePriceRef().equals(line.priceRef())
                || line.quantity().compareTo(BigDecimal.ONE) != 0 || line.amount() != official.total()
                || line.discountAmount() != 0 || line.proration() || !line.taxInclusive()
                || line.taxAmount() != official.tax() || !monthly.path("taxName").isTextual()
                || !monthly.path("taxName").asText().equals(line.taxName())
                || !monthly.path("taxRateBasisPoints").isIntegralNumber()
                || !Objects.equals(monthly.path("taxRateBasisPoints").intValue(), line.taxRateBasisPoints())
                || !Objects.equals(expectedStart, line.periodStartEpochSec())
                || !Objects.equals(expectedEnd, line.periodEndEpochSec())) throw retry();
        return expectedEnd;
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
