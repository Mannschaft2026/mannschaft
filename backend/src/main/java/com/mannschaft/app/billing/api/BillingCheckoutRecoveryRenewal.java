package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.billing.BillingContractService;
import com.mannschaft.app.billing.invoice.BillingInvoiceOwner;
import com.mannschaft.app.billing.invoice.BillingInvoiceProjectionService;
import com.mannschaft.app.billing.invoice.StripeInvoiceRetriever;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.InvoiceView;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 通常の署名済み更新の中で、回収した期限付き権利だけを次の入金期間へ延長する。 */
@Service
@RequiredArgsConstructor
public class BillingCheckoutRecoveryRenewal {
    private final BillingCheckoutAttemptRepository attempts;
    private final BillingContractService billing;
    private final ObjectMapper mapper;
    private final BillingInvoiceProjectionService projection;
    private final StripeInvoiceRetriever invoices;

    public boolean requiresVerifiedPayment(UUID contractId, String subscriptionId) {
        return contractId != null && subscriptionId != null && attempts.findByStripeSubscriptionRef(subscriptionId)
                .filter(attempt -> contractId.equals(attempt.getContractId()))
                .isPresent() && billing.hasRecoveredApprovedCheckout(contractId, subscriptionId);
    }

    public record VerifiedCycle(InvoiceView invoice, BillingContractService.ApprovedPaidPeriod period) { }

    public Optional<VerifiedCycle> prepare(BillingInvoiceOwner owner, InvoiceView signed, boolean livemode, String payload) {
        if (owner.contractId() == null || signed.subscriptionRef() == null) return Optional.empty();
        var attempt = attempts.findByStripeSubscriptionRef(signed.subscriptionRef()).orElse(null);
        if (attempt == null || !owner.contractId().equals(attempt.getContractId())
                || !billing.hasRecoveredApprovedCheckout(owner.contractId(), signed.subscriptionRef())) return Optional.empty();
        try {
            var raw = mapper.readTree(payload).path("data").path("object");
            if (!"paid".equals(signed.status()) || !"subscription_cycle".equals(signed.billingReason())
                    || !"jpy".equalsIgnoreCase(signed.currency()) || !Objects.equals(attempt.getMonthlyAmount(), signed.total())
                    || !raw.path("amount_paid").isIntegralNumber() || raw.path("amount_paid").asLong() != signed.total()
                    || raw.path("paid_out_of_band").asBoolean(false)) throw retry();
            var official = invoices.retrieve(signed.id()).orElseThrow(this::retry);
            if (!Objects.equals(signed.id(), official.id()) || !Objects.equals(signed.customerRef(), official.customerRef())
                    || !Objects.equals(signed.subscriptionRef(), official.subscriptionRef())) throw retry();
            return Optional.of(new VerifiedCycle(official, paidPeriod(attempt, owner, official, livemode)));
        } catch (JsonProcessingException e) {
            throw new StripeWebhookRetryableException("回収後の継続請求の承認条件を確認できません", e);
        }
    }

    public void apply(VerifiedCycle evidence, BillingInvoiceOwner owner, long eventCreatedEpoch) {
        var projected = projection.projectApprovedCheckoutPayment(evidence.invoice(), owner, eventCreatedEpoch);
        if (!billing.extendRecoveredApprovedCheckout(owner.contractId(), evidence.invoice().subscriptionRef(), () -> {
            if (!projected.eventStateApplied()) throw retry();
            return evidence.period();
        })) throw retry();
    }

    private BillingContractService.ApprovedPaidPeriod paidPeriod(BillingCheckoutAttemptEntity attempt, BillingInvoiceOwner owner,
                                                                  InvoiceView invoice, boolean livemode) {
        if (attempt.getStatus() != BillingCheckoutAttemptStatus.ACTIVE || !Objects.equals(attempt.getStripeLivemode(), livemode)
                || !Objects.equals(attempt.getStripeCustomerRef(), invoice.customerRef()) || !"paid".equals(invoice.status())
                || !"subscription_cycle".equals(invoice.billingReason()) || !"jpy".equalsIgnoreCase(invoice.currency())
                || !Objects.equals(attempt.getMonthlyAmount(), invoice.total()) || invoice.discount() != 0
                || !invoice.linesComplete() || invoice.lines().size() != 1) throw retry();
        try {
            var snapshot = mapper.readTree(attempt.getQuoteSnapshot());
            var monthly = snapshot.path("monthly");
            var line = invoice.lines().getFirst();
            if (!owner.billingCustomerId().toString().equals(snapshot.path("customerId").asText())
                    || !line.subscriptionItem() || line.proration() || !line.comparableNumbersPresent()
                    || line.quantity() == null || line.quantity().compareTo(BigDecimal.ONE) != 0
                    || !Objects.equals(attempt.getStripePriceRef(), line.priceRef()) || line.amount() != invoice.total()
                    || line.discountAmount() != 0 || !line.taxInclusive() || line.taxAmount() != invoice.tax()
                    || !Objects.equals(monthly.path("taxName").asText(), line.taxName())
                    || !monthly.path("taxRateBasisPoints").isIntegralNumber()
                    || !Objects.equals(monthly.path("taxRateBasisPoints").intValue(), line.taxRateBasisPoints())
                    || line.periodStartEpochSec() == null || line.periodEndEpochSec() == null) throw retry();
            return new BillingContractService.ApprovedPaidPeriod(
                    Instant.ofEpochSecond(line.periodStartEpochSec()), Instant.ofEpochSecond(line.periodEndEpochSec()));
        } catch (JsonProcessingException e) {
            throw new StripeWebhookRetryableException("回収後の継続請求の承認条件を確認できません", e);
        }
    }

    private StripeWebhookRetryableException retry() {
        return new StripeWebhookRetryableException("回収後の継続請求の入金と期間を確認できません");
    }
}
