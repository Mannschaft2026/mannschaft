package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.common.transaction.NonTransactionalEntryGuard;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.EscrowRefundDetails;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.EscrowReversalDetails;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 退会前の元試行と一致する個別Refund・明示巻戻しの成立証拠をStripeから読み取る。 */
@Service
@RequiredArgsConstructor
public class EscrowRefundWithdrawalEvidenceService {
    private final StripePaymentProvider stripe;

    public record Succeeded(EscrowRefundDetails refund, EscrowReversalDetails reversal) {}

    /** 既に登録された個別返金を確認する。成立証拠が揃わない場合は照合待ちを維持する。 */
    public Optional<Succeeded> findSucceeded(EscrowRefundAttempt attempt, String knownRefundId) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        if (!hasPayerSubmission(attempt, knownRefundId)) return Optional.empty();

        var metadata = EscrowRefundRecoveryService.stripeEvidenceMetadata(attempt);
        var refund = stripe.retrieveEscrowRefund(knownRefundId);
        if (refund == null || !knownRefundId.equals(refund.refundId()) || !"succeeded".equals(refund.status())
                || !attempt.getStripePaymentIntentId().equals(refund.paymentIntentId())
                || !attempt.getStripeChargeId().equals(refund.chargeId())
                || attempt.getStripeRefundAmount() != refund.amountMinor()
                || !attempt.getCurrency().equalsIgnoreCase(refund.currency())
                || refund.transferReversalId() != null || !metadata.equals(refund.metadata())) return Optional.empty();

        var charge = stripe.retrieveRefundableCharge(attempt.getStripePaymentIntentId());
        long previouslyRefunded = attempt.getStripeRefundedBefore();
        if (charge == null || !attempt.getStripePaymentIntentId().equals(charge.paymentIntentId())
                || !attempt.getStripeChargeId().equals(charge.chargeId())
                || !attempt.getStripeTransferId().equals(charge.transferId())
                || !attempt.getCurrency().equalsIgnoreCase(charge.currency())
                || charge.refundedMinor() < previouslyRefunded || charge.refundedMinor() > charge.capturedMinor()
                || charge.refundedMinor() - previouslyRefunded < refund.amountMinor()) return Optional.empty();

        String knownReversalId = attempt.getStripeTransferReversalId();
        var reversalEvidence = knownReversalId == null
                ? stripe.findEscrowReversal(attempt.getStripeTransferId(), attempt.getId().toString())
                : Optional.ofNullable(stripe.retrieveEscrowReversal(attempt.getStripeTransferId(), knownReversalId));
        return reversalEvidence.filter(reversal -> reversal.reversalId() != null && !reversal.reversalId().isBlank()
                        && (knownReversalId == null || knownReversalId.equals(reversal.reversalId()))
                        && attempt.getStripeTransferId().equals(reversal.transferId())
                        && attempt.getSettlementAmount() == reversal.amountMinor()
                        && attempt.getCurrency().equalsIgnoreCase(reversal.currency()) && metadata.equals(reversal.metadata()))
                .map(reversal -> new Succeeded(refund, reversal));
    }

    private boolean hasPayerSubmission(EscrowRefundAttempt attempt, String refundId) {
        // PAYEE の application fee 巻戻しを同じ返金へ帰属できる資料は現在の読取型に含まれていない。
        return attempt != null && refundId != null && !refundId.isBlank()
                && attempt.getStatus() == EscrowRefundAttempt.Status.COMPLETED
                && "REFUND".equals(attempt.getOperation()) && attempt.getFeeBearer() == FeeBearer.PAYER
                && attempt.getDispatchStartedAt() != null && attempt.getId() != null && attempt.getEscrowId() != null
                && attempt.getActorUserId() != null && attempt.getRefundSequence() != null
                && attempt.getStripePaymentIntentId() != null && !attempt.getStripePaymentIntentId().isBlank()
                && attempt.getStripeChargeId() != null && !attempt.getStripeChargeId().isBlank()
                && attempt.getStripeTransferId() != null && !attempt.getStripeTransferId().isBlank()
                && attempt.getCurrency() != null && !attempt.getCurrency().isBlank()
                && attempt.getStripeRefundAmount() != null && attempt.getStripeRefundAmount() > 0
                && attempt.getStripeRefundAmount().equals(attempt.getSettlementAmount())
                && attempt.getStripeRefundedBefore() != null && attempt.getStripeRefundedBefore() >= 0;
    }
}
