package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.stripe.exception.StripeException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 未公開: 署名された開始イベントと Subscription/Schedule/支払手段の正本を照合する。 */
@Service
@RequiredArgsConstructor
public class BillingCheckoutSubscriptionWebhookDispatcher {
    private final StripePaymentProvider signature;
    private final BillingApprovedCheckoutStripeGateway stripe;
    private final BillingCheckoutSubscriptionBindingService binding;
    private final ObjectMapper mapper;

    public boolean handle(String payload, String signatureHeader) {
        var verified = signature.constructBillingSubscriptionEvent(payload, signatureHeader);
        if (!"customer.subscription.created".equals(verified.type())) return false;
        try {
            var root = mapper.readTree(payload); var object = root.path("data").path("object");
            if (!object.path("metadata").hasNonNull("billingCheckoutAttemptId")) return false;
            if (!root.path("livemode").isBoolean() || blank(verified.eventId()) || blank(verified.subscriptionId())
                    || !Objects.equals(root.path("id").asText(), verified.eventId())
                    || !"subscription".equals(object.path("object").asText())
                    || !Objects.equals(object.path("id").asText(), verified.subscriptionId())
                    || root.path("livemode").booleanValue() != verified.livemode()) throw retry();
            UUID attemptId = UUID.fromString(object.path("metadata").path("billingCheckoutAttemptId").asText());
            Map<String,String> metadata = mapper.convertValue(object.path("metadata"), new TypeReference<Map<String,String>>() { });
            binding.bind(attemptId, verifyStartedSubscription(verified.subscriptionId(), verified.livemode(), metadata, false));
            return true;
        } catch (StripeWebhookRetryableException e) { throw e; }
        catch (JsonProcessingException | StripeException | RuntimeException e) {
            throw new StripeWebhookRetryableException("翌月 Subscription の Stripe 正本を確認できません", e);
        }
    }
    /** 開始時の Subscription と Schedule を現在の Stripe 正本で再照合する。 */
    BillingCheckoutSubscriptionBindingService.Evidence verifyStartedSubscription(
            String subscriptionId, boolean livemode, Map<String, String> metadata, boolean recovery) throws StripeException {
        var sub = stripe.retrieveSubscription(subscriptionId);
        if (sub == null || !Objects.equals(subscriptionId, sub.getId()) || !"active".equals(sub.getStatus())
                || !Objects.equals(livemode, sub.getLivemode()) || !metadata.equals(sub.getMetadata())
                || blank(sub.getSchedule()) || blank(sub.getCustomer()) || blank(sub.getDefaultPaymentMethod())
                || sub.getCurrentPeriodStart() == null || sub.getCurrentPeriodEnd() == null
                || sub.getItems() == null || !Boolean.FALSE.equals(sub.getItems().getHasMore())
                || sub.getItems().getData() == null || sub.getItems().getData().size() != 1) throw retry();
        var item = sub.getItems().getData().get(0);
        if (item == null || !Objects.equals(1L, item.getQuantity()) || item.getPrice() == null
                || item.getTaxRates() == null || item.getTaxRates().size() != 1 || item.getTaxRates().get(0) == null) throw retry();
        var price = item.getPrice(); var tax = item.getTaxRates().get(0);
        if (blank(price.getId()) || !Objects.equals(livemode, price.getLivemode())
                || !"jpy".equalsIgnoreCase(price.getCurrency()) || price.getUnitAmount() == null || price.getRecurring() == null
                || !"month".equals(price.getRecurring().getInterval()) || !Objects.equals(1L, price.getRecurring().getIntervalCount())
                || !("inclusive".equals(price.getTaxBehavior()) || "unspecified".equals(price.getTaxBehavior()))
                || blank(tax.getId()) || !Boolean.TRUE.equals(tax.getInclusive())
                || !Objects.equals(livemode, tax.getLivemode()) || !"JP".equals(tax.getCountry())
                || !Objects.equals(metadata.get("taxName"), tax.getDisplayName()) || tax.getPercentage() == null
                || tax.getPercentage().multiply(BigDecimal.valueOf(100)).compareTo(new BigDecimal(metadata.get("taxBasisPoints"))) != 0) throw retry();
        var schedule = stripe.retrieveSchedule(sub.getSchedule());
        if (schedule == null || !Objects.equals(sub.getSchedule(), schedule.getId()) || !"active".equals(schedule.getStatus())
                || !Objects.equals(sub.getId(), schedule.getSubscription()) || !Objects.equals(sub.getCustomer(), schedule.getCustomer())
                || !Objects.equals(livemode, schedule.getLivemode()) || !metadata.equals(schedule.getMetadata())
                || schedule.getPhases() == null || schedule.getPhases().size() != 1) throw retry();
        var phase = schedule.getPhases().get(0);
        if (phase == null || !Objects.equals(sub.getCurrentPeriodStart(), phase.getStartDate())
                || !Objects.equals(sub.getCurrentPeriodEnd(), phase.getEndDate())
                || !Objects.equals(sub.getDefaultPaymentMethod(), phase.getDefaultPaymentMethod()) || !metadata.equals(phase.getMetadata())
                || phase.getItems() == null || phase.getItems().size() != 1) throw retry();
        var phaseItem = phase.getItems().get(0);
        if (phaseItem == null || !Objects.equals(price.getId(), phaseItem.getPrice()) || !Objects.equals(1L, phaseItem.getQuantity())
                || phaseItem.getTaxRates() == null || phaseItem.getTaxRates().size() != 1 || phaseItem.getTaxRates().get(0) == null
                || !Objects.equals(tax.getId(), phaseItem.getTaxRates().get(0).getId())) throw retry();
        if (recovery) {
            BillingApprovedCheckoutStripeGateway.requireApprovedScheduleCollection(schedule, phase, phaseItem);
            BillingApprovedCheckoutStripeGateway.requireApprovedSubscriptionCollection(sub, item);
        }
        var method = stripe.retrievePaymentMethod(sub.getDefaultPaymentMethod());
        if (method == null || !Objects.equals(sub.getDefaultPaymentMethod(), method.getId())
                || !Objects.equals(sub.getCustomer(), method.getCustomer()) || !Objects.equals(livemode, method.getLivemode())) throw retry();
        return new BillingCheckoutSubscriptionBindingService.Evidence(sub.getId(), schedule.getId(), sub.getCustomer(),
                method.getId(), method.getCustomer(), price.getId(), price.getCurrency(), price.getUnitAmount(), price.getRecurring().getInterval(),
                price.getRecurring().getIntervalCount(), tax.getId(), Instant.ofEpochSecond(sub.getCurrentPeriodStart()),
                Instant.ofEpochSecond(sub.getCurrentPeriodEnd()), livemode, metadata);
    }
    private boolean blank(String value) { return value == null || value.isBlank(); }
    private StripeWebhookRetryableException retry() { return new StripeWebhookRetryableException("翌月 Subscription の証拠が一致しません"); }
}
