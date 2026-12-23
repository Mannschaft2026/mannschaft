package com.mannschaft.app.billing.api;

import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.billing.BillingContractRepository;
import com.mannschaft.app.billing.ContractStatus;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 署名・Stripe 正本の照合済み証拠を、同じ初回試行と契約へ原子的に結ぶ。 */
@Service
@RequiredArgsConstructor
class BillingCheckoutSubscriptionBindingService {
    record Evidence(String subscriptionId, String scheduleId, String customer, String paymentMethod, String paymentMethodCustomer,
                    String price, String currency, long monthlyAmount, String interval, long intervalCount, String taxRate,
                    Instant periodStart, Instant periodEnd, boolean livemode, Map<String,String> metadata) { }
    private final BillingCheckoutAttemptRepository attempts;
    private final BillingContractRepository contracts;
    private final ObjectMapper mapper;
    @Qualifier("wallClock") private final Clock clock;

    @Transactional
    void bind(UUID attemptId, Evidence e) {
        var a = attempts.findByIdForUpdate(attemptId).orElseThrow(this::retry);
        var c = contracts.findByIdForUpdate(a.getContractId()).orElseThrow(this::retry);
        try {
            var snapshot = mapper.readTree(a.getQuoteSnapshot());
            var monthly = snapshot.path("monthly");
            Instant expectedEnd = a.getNextStartAt().atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).plusMonths(1).toInstant();
            var terms = new BillingApprovedCheckoutStripeGateway.Terms(a.getId(), a.getContractId(), a.getQuoteId(), a.getApprovalId(),
                    snapshot.path("scopeKind").asText(), snapshot.path("scopeId").asLong(), a.getStripeCustomerRef(), a.getStripePriceRef(),
                    snapshot.path("stripeTaxRate").asText(), monthly.path("taxName").asText(), monthly.path("taxRateBasisPoints").asInt(),
                    a.getInitialAmount(), a.getMonthlyAmount(), a.getCurrency(), a.getNextStartAt(), a.getNextStartAt().minusSeconds(60), "binding", null, null);
            if (e == null || blank(e.subscriptionId()) || a.getStatus() != BillingCheckoutAttemptStatus.ACTIVE
                    || a.getInitialAmount() == null || a.getInitialAmount() < 0 || a.getStripeLivemode() == null
                    || blank(a.getStripeScheduleRef()) || blank(a.getStripeSessionRef()) || blank(a.getStripeCustomerRef())
                    || (a.getInitialAmount() > 0 && blank(a.getStripeInitialInvoiceRef()))
                    || (a.getInitialAmount() == 0 && a.getStripeInitialInvoiceRef() != null)
                    || blank(a.getStripeInitialIntentRef()) || blank(a.getVerifiedCheckoutEventRef())
                    || blank(a.getStripePaymentMethodRef()) || blank(a.getStripePriceRef()) || blank(e.scheduleId())
                    || !Objects.equals(a.getStripeLivemode(), e.livemode()) || !Objects.equals(a.getStripeScheduleRef(), e.scheduleId())
                    || !Objects.equals(a.getStripeCustomerRef(), e.customer()) || !Objects.equals(e.customer(), e.paymentMethodCustomer())
                    || !Objects.equals(a.getStripePaymentMethodRef(), e.paymentMethod()) || !Objects.equals(a.getStripePriceRef(), e.price())
                    || !"JPY".equalsIgnoreCase(a.getCurrency()) || !"JPY".equalsIgnoreCase(e.currency()) || !Objects.equals(a.getMonthlyAmount(), e.monthlyAmount())
                    || !"month".equals(e.interval()) || e.intervalCount() != 1 || !Objects.equals(terms.taxRate(), e.taxRate())
                    || !Objects.equals(a.getNextStartAt(), e.periodStart()) || !Objects.equals(expectedEnd, e.periodEnd())
                    || clock.instant().isBefore(a.getNextStartAt()) || !BillingApprovedCheckoutStripeGateway.metadataOf(terms).equals(e.metadata())
                    || c.getStatus() != ContractStatus.ACTIVE || !Objects.equals(c.getStripeCheckoutSessionRef(), a.getStripeSessionRef())
                    || !Objects.equals(c.getPspCustomerRef(), a.getStripeCustomerRef()) || c.getBillingCustomerId() == null
                    || !Objects.equals(c.getBillingCustomerId().toString(), snapshot.path("customerId").asText())
                    || !Objects.equals(c.getScopeKind().name(), snapshot.path("scopeKind").asText())
                    || !Objects.equals(c.getScopeId(), snapshot.path("scopeId").asLong())
                    || c.getCurrentPeriodEnd() == null || c.getCurrentPeriodEnd().isBefore(a.getNextStartAt().atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toLocalDateTime())
                    || (a.getStripeSubscriptionRef() != null && !a.getStripeSubscriptionRef().equals(e.subscriptionId()))
                    || (c.getPspSubscriptionRef() != null && !c.getPspSubscriptionRef().equals(e.subscriptionId()))) throw retry();
            a.attachSubscription(e.subscriptionId(), clock.instant());
            c.setPspSubscriptionRef(e.subscriptionId());
            contracts.saveAndFlush(c);
            attempts.saveAndFlush(a);
        } catch (JsonProcessingException | NullPointerException | IllegalArgumentException ex) {
            throw new StripeWebhookRetryableException("翌月 Subscription の紐付けを確認できません", ex);
        }
    }
    private boolean blank(String value) { return value == null || value.isBlank(); }
    private StripeWebhookRetryableException retry() { return new StripeWebhookRetryableException("翌月 Subscription が承認済み試行と一致しません"); }
}
