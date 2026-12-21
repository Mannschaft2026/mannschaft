package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.common.transaction.NonTransactionalEntryGuard;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 退会後の決済再試行で、Stripeへの読取だけを用いて登録済み個別返金を照合する。 */
@Slf4j
@Service
public class EscrowRefundWithdrawalReconciliationService {
    private static final int MAX_ATTEMPTS_PER_RETRY = 25;

    private final EscrowRefundAttemptRepository attempts;
    private final EscrowTransactionRepository escrows;
    private final RefundRepository refunds;
    private final EscrowRefundWithdrawalEvidenceService evidence;
    private final EscrowWebhookService projection;
    private final TransactionTemplate transaction;

    public EscrowRefundWithdrawalReconciliationService(EscrowRefundAttemptRepository attempts,
            EscrowTransactionRepository escrows, RefundRepository refunds,
            EscrowRefundWithdrawalEvidenceService evidence, EscrowWebhookService projection,
            PlatformTransactionManager manager) {
        this.attempts = attempts;
        this.escrows = escrows;
        this.refunds = refunds;
        this.evidence = evidence;
        this.projection = projection;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public void reconcileForWithdrawal(long userId) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        var candidates = attempts.findPendingWithdrawalRefunds(userId, EscrowRefundAttempt.Status.COMPLETED,
                FeeBearer.PAYER, RefundStatus.PENDING, PageRequest.of(0, MAX_ATTEMPTS_PER_RETRY));
        for (var attempt : candidates) {
            try {
                reconcileAttempt(userId, attempt);
            } catch (RuntimeException failure) {
                // Stripeの結果が取れなかった行は保留し、他の候補の照合を続ける。
                log.warn("エスクロー返金の退会照合を保留します attemptId={}, failureClass={}",
                        attempt.getId(), failure.getClass().getSimpleName());
            }
        }
    }

    private void reconcileAttempt(long userId, EscrowRefundAttempt attempt) {
        var refund = refunds.findByEscrowRefundAttemptId(attempt.getId()).orElse(null);
        if (!matchesPendingRefund(attempt, refund, userId)) return;
        var observed = Observed.of(attempt, refund);
        evidence.findSucceeded(attempt, observed.refundId())
                .filter(result -> observed.refundId().equals(result.refund().refundId()))
                .ifPresent(result -> transaction.executeWithoutResult(tx -> apply(userId, observed)));
    }

    private void apply(long userId, Observed observed) {
        // 外部照会の後、既存の返金・確定と同じ escrow → attempt → refund の順にロックする。
        var escrow = escrows.findByIdForUpdate(observed.escrowId()).orElse(null);
        if (escrow == null || !observed.paymentIntentId().equals(escrow.getStripePaymentIntentId())
                || !observed.currency().equalsIgnoreCase(escrow.getCurrency())) return;
        var attempt = attempts.findByIdForUpdate(observed.attemptId()).orElse(null);
        if (attempt == null) return;
        var refund = refunds.findByIdForUpdate(observed.refundRowId()).orElse(null);
        if (matchesPendingRefund(attempt, refund, userId) && observed.equals(Observed.of(attempt, refund))) {
            projection.recordRefundSucceeded(escrow, refund);
        }
    }

    private boolean matchesPendingRefund(EscrowRefundAttempt attempt, RefundEntity refund, long userId) {
        return refund != null && attempt.getStatus() == EscrowRefundAttempt.Status.COMPLETED
                && attempt.getFeeBearer() == FeeBearer.PAYER && "REFUND".equals(attempt.getOperation()) && attempt.getDispatchStartedAt() != null
                && Objects.equals(userId, attempt.getActorUserId()) && Objects.equals(userId, refund.getRefundedByUserId())
                && attempt.getId().equals(refund.getEscrowRefundAttemptId())
                && attempt.getEscrowId().equals(refund.getEscrowTransactionId())
                && refund.getStatus() == RefundStatus.PENDING
                && refund.getStripeRefundId() != null && !refund.getStripeRefundId().isBlank()
                && attempt.getSettlementAmount() != null && attempt.getSettlementAmount().equals(refund.getAmount())
                && attempt.getCurrency() != null && attempt.getCurrency().equalsIgnoreCase(refund.getCurrency());
    }

    private record Observed(UUID attemptId, UUID escrowId, UUID refundRowId, String paymentIntentId, String currency,
                            String refundId, Instant dispatchStartedAt, Instant updatedAt, Long amount,
                            String chargeId, String transferId, FeeBearer feeBearer, Integer sequence,
                            Long stripeRefundAmount, Long stripeRefundedBefore) {
        static Observed of(EscrowRefundAttempt attempt, RefundEntity refund) {
            return new Observed(attempt.getId(), attempt.getEscrowId(), refund.getId(),
                    attempt.getStripePaymentIntentId(), attempt.getCurrency(), refund.getStripeRefundId(),
                    attempt.getDispatchStartedAt(), attempt.getUpdatedAt(), attempt.getSettlementAmount(),
                    attempt.getStripeChargeId(), attempt.getStripeTransferId(), attempt.getFeeBearer(),
                    attempt.getRefundSequence(), attempt.getStripeRefundAmount(), attempt.getStripeRefundedBefore());
        }
    }
}
