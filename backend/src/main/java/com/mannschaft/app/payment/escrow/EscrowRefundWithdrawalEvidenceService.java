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
    Optional<Succeeded> findSucceeded(EscrowRefundAttempt attempt, String knownRefundId) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        return readSucceeded(stripe, attempt, knownRefundId);
    }

    /** 既存Refund IDの照会だけを行う。Webhookはエスクロー行を保持したまま呼び出す。 */
    static Optional<Succeeded> readSucceeded(StripePaymentProvider stripe, EscrowRefundAttempt attempt, String knownRefundId) {
        if (knownRefundId == null || knownRefundId.isBlank()
                || !hasPayerSnapshot(attempt) || attempt.getStatus() != EscrowRefundAttempt.Status.COMPLETED) {
            return Optional.empty();
        }

        var refund = stripe.retrieveEscrowRefund(knownRefundId);
        if (refund == null || !knownRefundId.equals(refund.refundId()) || !matchesRefund(attempt, refund)) {
            return Optional.empty();
        }

        var charge = stripe.retrieveRefundableCharge(attempt.getStripePaymentIntentId());
        long previouslyRefunded = attempt.getStripeRefundedBefore();
        if (charge == null || !attempt.getStripePaymentIntentId().equals(charge.paymentIntentId())
                || !attempt.getStripeChargeId().equals(charge.chargeId())
                || !attempt.getStripeTransferId().equals(charge.transferId())
                || !attempt.getCurrency().equalsIgnoreCase(charge.currency())
                || charge.refundedMinor() < previouslyRefunded || charge.refundedMinor() > charge.capturedMinor()
                || charge.refundedMinor() - previouslyRefunded < refund.amountMinor()) return Optional.empty();

        String knownReversalId = attempt.getStripeTransferReversalId();
        return reversalEvidence(stripe, attempt, refund, knownReversalId);
    }

    private static Optional<Succeeded> reversalEvidence(StripePaymentProvider stripe, EscrowRefundAttempt attempt,
            EscrowRefundDetails refund, String knownReversalId) {
        var metadata = EscrowRefundRecoveryService.stripeEvidenceMetadata(attempt);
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

    /** 返金送信を担当済みで、個別に成功した外部結果が存在する場合だけ未記帳試行を照合する。 */
    Optional<Succeeded> findUnrecordedSucceeded(EscrowRefundAttempt attempt, EscrowTransactionEntity escrow,
            String destination) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        if (!hasPayerSnapshot(attempt) || attempt.getStatus() != EscrowRefundAttempt.Status.RESERVED
                || attempt.getPayerDispatchStage() != EscrowRefundAttempt.PayerDispatchStage.REFUND_DISPATCHED
                || attempt.getStripeTransferReversalId() == null || attempt.getStripeTransferReversalId().isBlank()
                || destination == null || destination.isBlank() || !attempt.getEscrowId().equals(escrow.getId())
                || !attempt.getStripePaymentIntentId().equals(escrow.getStripePaymentIntentId())
                || !attempt.getCurrency().equalsIgnoreCase(escrow.getCurrency())) return Optional.empty();

        var refund = stripe.findEscrowRefund(attempt.getStripePaymentIntentId(), attempt.getId().toString()).orElse(null);
        if (refund == null || !matchesRefund(attempt, refund)) return Optional.empty();
        var charge = stripe.retrieveRefundableCharge(attempt.getStripePaymentIntentId());
        if (charge == null || !attempt.getStripePaymentIntentId().equals(charge.paymentIntentId())
                || !attempt.getStripeChargeId().equals(charge.chargeId()) || !attempt.getStripeTransferId().equals(charge.transferId())
                || !attempt.getCurrency().equalsIgnoreCase(charge.currency()) || escrow.getAmount() != charge.capturedMinor()
                || charge.refundedMinor() > charge.capturedMinor() || charge.refundedMinor() < attempt.getStripeRefundedBefore()
                || charge.refundedMinor() - attempt.getStripeRefundedBefore() != refund.amountMinor()
                || !destination.equals(stripe.retrieveTransferDestination(attempt.getStripeTransferId()))) return Optional.empty();

        return reversalEvidence(stripe, attempt, refund, attempt.getStripeTransferReversalId());
    }

    private static boolean matchesRefund(EscrowRefundAttempt attempt, EscrowRefundDetails refund) {
        return refund.refundId() != null && !refund.refundId().isBlank() && "succeeded".equals(refund.status())
                && attempt.getStripePaymentIntentId().equals(refund.paymentIntentId())
                && attempt.getStripeChargeId().equals(refund.chargeId())
                && attempt.getStripeRefundAmount() == refund.amountMinor() && attempt.getCurrency().equalsIgnoreCase(refund.currency())
                && refund.transferReversalId() == null && EscrowRefundRecoveryService.stripeEvidenceMetadata(attempt).equals(refund.metadata());
    }

    private static boolean hasPayerSnapshot(EscrowRefundAttempt attempt) {
        // PAYEE の application fee 巻戻しを同じ返金へ帰属できる資料は現在の読取型に含まれていない。
        return attempt != null && "REFUND".equals(attempt.getOperation()) && attempt.getFeeBearer() == FeeBearer.PAYER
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
