package com.mannschaft.app.payment.stripe;

import com.stripe.exception.StripeException;
import com.stripe.model.Subscription;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** 通常解約撤回の既存操作について、Stripe の一つの Subscription 実物からだけ証拠を作る。 */
final class BillingResumeEvidenceReader {
    interface Retrieval { Subscription retrieve(String id) throws StripeException; }
    private final Retrieval retrieval;
    BillingResumeEvidenceReader(Retrieval retrieval) { this.retrieval = Objects.requireNonNull(retrieval); }

    Optional<StripePaymentProvider.BillingResumeEvidence> read(String subscriptionId, String customerId, UUID operationId)
            throws StripeException {
        if (subscriptionId == null || subscriptionId.isBlank() || customerId == null || customerId.isBlank()
                || operationId == null) return Optional.empty();
        Subscription sub = retrieval.retrieve(subscriptionId);
        if (sub == null || !subscriptionId.equals(sub.getId()) || !customerId.equals(sub.getCustomer())
                || !("active".equals(sub.getStatus()) || "past_due".equals(sub.getStatus()))
                || !Boolean.FALSE.equals(sub.getCancelAtPeriodEnd()) || sub.getCurrentPeriodEnd() == null
                || sub.getCurrentPeriodEnd() <= 0 || sub.getMetadata() == null
                || !operationId.toString().equals(sub.getMetadata().get("billingOperationId"))) return Optional.empty();
        return Optional.of(new StripePaymentProvider.BillingResumeEvidence(sub.getId(), sub.getCustomer(),
                operationId, sub.getCurrentPeriodEnd()));
    }
}
