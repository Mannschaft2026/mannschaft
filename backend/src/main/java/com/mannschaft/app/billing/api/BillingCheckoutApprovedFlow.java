package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.EntitlementErrorCode;
import com.mannschaft.app.common.BusinessException;
import com.stripe.exception.StripeException;
import com.stripe.model.checkout.Session;
import java.net.URI;
import java.time.Clock;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

/** 承認済み見積と durable 試行に限定する未公開 Checkout 起票境界。 */
@Service
@RequiredArgsConstructor
class BillingCheckoutApprovedFlow {
    private final BillingCheckoutActorOperations transactions;
    private final BillingCheckoutReturnUrlService returnUrls;
    private final BillingApprovedCheckoutStripeGateway stripe;
    @Qualifier("wallClock") private final Clock clock;

    BillingCheckoutApplicationService.CheckoutSessionResponse create(long actor, String session, UUID quoteId,
            UUID approvalId, String idempotencyKey) {
        var reservation = transactions.reserve(actor, session, quoteId, approvalId, idempotencyKey);
        var d = transactions.dispatch(reservation.attemptId(), actor, session, approvalId);
        try {
            var urls = returnUrls.urls(d, actor, session);
            String sessionId = d.existingSession();
            if (sessionId == null) {
                var latest = transactions.dispatch(reservation.attemptId(), actor, session, approvalId);
                requireSameTerms(d, latest);
                sessionId = latest.existingSession();
                if (sessionId == null) {
                    var terms = new BillingApprovedCheckoutStripeGateway.Terms(latest.attemptId(), latest.contractId(),
                            latest.quoteId(), latest.approvalId(), latest.scopeKind(), latest.scopeId(), latest.stripeCustomer(),
                            latest.stripePrice(), latest.stripeTaxRate(), latest.taxName(), latest.taxBasisPoints(),
                            latest.initialAmount(), latest.monthlyAmount(), latest.currency(), latest.nextStart(), latest.expiresAt(),
                            latest.productName(), urls.success(), urls.cancel());
                    Session created = stripe.createCheckout(terms);
                    if (created == null || blank(created.getId())) throw unavailable();
                    sessionId = created.getId();
                }
                d = latest;
            }
            Session actual = stripe.retrieveCheckout(sessionId);
            verifySession(d, sessionId, actual, urls);
            var latest = transactions.dispatch(reservation.attemptId(), actor, session, approvalId);
            requireSameTerms(d, latest);
            if (latest.existingSession() != null && !latest.existingSession().equals(sessionId)) throw unavailable();
            transactions.attachCheckout(reservation.attemptId(), sessionId, actor, session, approvalId);
            return new BillingCheckoutApplicationService.CheckoutSessionResponse(actual.getUrl(), d.expiresAt());
        } catch (StripeException e) {
            throw new BusinessException(EntitlementErrorCode.STRIPE_UNAVAILABLE, e);
        }
    }
    private void requireSameTerms(BillingCheckoutAttemptTransactionService.Dispatch a, BillingCheckoutAttemptTransactionService.Dispatch b) {
        if (!Objects.equals(a.attemptId(), b.attemptId()) || !Objects.equals(a.contractId(), b.contractId())
                || !Objects.equals(a.quoteId(), b.quoteId()) || !Objects.equals(a.approvalId(), b.approvalId())
                || !Objects.equals(a.billingCustomerId(), b.billingCustomerId()) || !Objects.equals(a.scopeKind(), b.scopeKind())
                || a.scopeId() != b.scopeId() || !Objects.equals(a.stripeCustomer(), b.stripeCustomer())
                || !Objects.equals(a.stripePrice(), b.stripePrice()) || !Objects.equals(a.stripeTaxRate(), b.stripeTaxRate())
                || !Objects.equals(a.taxName(), b.taxName()) || a.taxBasisPoints() != b.taxBasisPoints()
                || a.initialAmount() != b.initialAmount() || a.monthlyAmount() != b.monthlyAmount()
                || !Objects.equals(a.currency(), b.currency()) || !Objects.equals(a.nextStart(), b.nextStart())
                || !Objects.equals(a.expiresAt(), b.expiresAt()) || !Objects.equals(a.productName(), b.productName())) throw unavailable();
    }
    private void verifySession(BillingCheckoutAttemptTransactionService.Dispatch d, String id, Session s,
            BillingCheckoutReturnUrlService.Urls urls) {
        if (s == null || !Objects.equals(id, s.getId()) || !"open".equals(s.getStatus())
                || !Objects.equals(d.stripeCustomer(), s.getCustomer())
                || (s.getCurrency() == null ? d.initialAmount() != 0 : !"jpy".equalsIgnoreCase(s.getCurrency()))
                || !Objects.equals(d.expiresAt().getEpochSecond(), s.getExpiresAt()) || !d.expiresAt().isAfter(clock.instant())
                || blank(s.getUrl()) || !expectedMetadata(d).equals(s.getMetadata())
                || !Objects.equals(s.getSuccessUrl(), urls.success()) || !Objects.equals(s.getCancelUrl(), urls.cancel())
                || (d.initialAmount() == 0 ? !"setup".equals(s.getMode()) || (s.getAmountTotal() != null && s.getAmountTotal() != 0)
                    : !"payment".equals(s.getMode()) || !Objects.equals(s.getAmountTotal(), d.initialAmount()))) throw unavailable();
        try {
            URI uri = URI.create(s.getUrl());
            if (!"https".equals(uri.getScheme()) || !"checkout.stripe.com".equals(uri.getHost()) || uri.getUserInfo() != null) throw unavailable();
        } catch (IllegalArgumentException e) { throw unavailable(); }
    }
    private Map<String,String> expectedMetadata(BillingCheckoutAttemptTransactionService.Dispatch d) {
        return Map.ofEntries(Map.entry("billingCheckoutAttemptId", d.attemptId().toString()), Map.entry("billingContractId", d.contractId().toString()),
                Map.entry("billingQuoteId", d.quoteId().toString()), Map.entry("billingApprovalId", d.approvalId().toString()),
                Map.entry("scopeKind", d.scopeKind()), Map.entry("scopeId", Long.toString(d.scopeId())), Map.entry("initialAmount", Long.toString(d.initialAmount())),
                Map.entry("monthlyAmount", Long.toString(d.monthlyAmount())), Map.entry("nextStart", Long.toString(d.nextStart().getEpochSecond())), Map.entry("stripePrice", d.stripePrice()),
                Map.entry("stripeTaxRate", d.stripeTaxRate()), Map.entry("taxBasisPoints", Integer.toString(d.taxBasisPoints())), Map.entry("taxName", d.taxName()));
    }
    private boolean blank(String s) { return s == null || s.isBlank(); }
    private BusinessException unavailable() { return new BusinessException(EntitlementErrorCode.STRIPE_UNAVAILABLE); }
}
