package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.common.paging.PageRequests;
import com.mannschaft.app.common.transaction.NonTransactionalEntryGuard;
import com.mannschaft.app.payment.connect.ConnectAccountRepository;
import java.util.List;
import java.util.function.Consumer;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 退会後の決済再試行で、Stripeの個別返金を読み取って記帳を収束させる。 */
@Slf4j
@Service
public class EscrowRefundWithdrawalReconciliationService {
    private static final int MAX_ATTEMPTS_PER_RETRY = 25;

    private final EscrowRefundAttemptRepository attempts;
    private final EscrowTransactionRepository escrows;
    private final RefundRepository refunds;
    private final EscrowRefundWithdrawalEvidenceService evidence;
    private final EscrowWebhookService projection;
    private final ConnectAccountRepository accounts;
    private final EscrowRefundAccounting accounting;
    private final EscrowRefundReauthorizationRepository histories;
    private final TransactionTemplate transaction;

    public EscrowRefundWithdrawalReconciliationService(EscrowRefundAttemptRepository attempts,
            EscrowTransactionRepository escrows, RefundRepository refunds,
            EscrowRefundWithdrawalEvidenceService evidence, EscrowWebhookService projection,
            PlatformTransactionManager manager, ConnectAccountRepository accounts, EscrowRefundAccounting accounting,
            EscrowRefundReauthorizationRepository histories) {
        this.attempts = attempts;
        this.escrows = escrows;
        this.refunds = refunds;
        this.evidence = evidence;
        this.projection = projection;
        this.accounts = accounts;
        this.accounting = accounting;
        this.histories = histories;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public void reconcileForWithdrawal(long userId) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        var page = PageRequests.of(0, MAX_ATTEMPTS_PER_RETRY);
        var pending = attempts.findPendingWithdrawalRefunds(userId, EscrowRefundAttempt.Status.COMPLETED,
                FeeBearer.PAYER, RefundStatus.PENDING, page);
        reconcileEach(pending, attempt -> reconcileAttempt(userId, attempt));
        var unrecorded = attempts.findUnrecordedWithdrawalRefunds(userId, EscrowRefundAttempt.Status.RESERVED,
                FeeBearer.PAYER, EscrowRefundAttempt.PayerDispatchStage.REFUND_DISPATCHED, page);
        reconcileEach(unrecorded, attempt -> reconcileUnrecorded(userId, attempt));
    }

    private void reconcileEach(List<EscrowRefundAttempt> candidates, Consumer<EscrowRefundAttempt> reconcile) {
        for (var attempt : candidates) {
            try {
                reconcile.accept(attempt);
            } catch (RuntimeException failure) {
                // Stripeの結果が取れなかった行は保留し、他の候補の照合を続ける。
                log.warn("エスクロー返金の退会照合を保留します attemptId={}, failureClass={}",
                        attempt.getId(), failure.getClass().getSimpleName());
            }
        }
    }

    private void reconcileUnrecorded(long userId, EscrowRefundAttempt attempt) {
        if (!matchesUnrecordedAttempt(attempt, userId)) return;
        var escrow = escrows.findById(attempt.getEscrowId()).orElse(null);
        if (escrow == null || escrow.getPayeeConnectAccountId() == null) return;
        var account = accounts.findById(escrow.getPayeeConnectAccountId()).orElse(null);
        if (account == null) return;
        var observed = Observed.of(attempt, null);
        var quote = EscrowSnapshot.of(escrow, account.getStripeAccountId());
        evidence.findUnrecordedSucceeded(attempt, escrow, quote.destination())
                .ifPresent(result -> transaction.executeWithoutResult(tx -> applyUnrecorded(userId, observed, quote, result)));
    }

    private void applyUnrecorded(long userId, Observed observed, EscrowSnapshot quote,
            EscrowRefundWithdrawalEvidenceService.Succeeded evidence) {
        // 外部照会を終えてから、本人向け返金と同じ順序でロックし、元試行の不変性を検証する。
        var escrow = escrows.findByIdForUpdate(observed.escrowId()).orElse(null);
        if (escrow == null || !quote.accountId().equals(escrow.getPayeeConnectAccountId())) return;
        var account = accounts.findById(quote.accountId()).orElse(null);
        if (account == null || !quote.equals(EscrowSnapshot.of(escrow, account.getStripeAccountId()))) return;
        var attempt = attempts.findByIdForUpdate(observed.attemptId()).orElse(null);
        if (!matchesUnrecordedAttempt(attempt, userId) || !observed.equals(Observed.of(attempt, null))) return;

        accounting.recordUnrecordedPayerRefund(escrow, attempt, evidence).ifPresent(result -> {
            histories.findByEscrowRefundAttemptIdAndActorUserIdAndStripeRefundIdIsNull(attempt.getId(), userId)
                    .ifPresent(history -> history.recordSentRefund(evidence.refund().refundId()));
            attempt.complete(result);
            attempts.saveAndFlush(attempt);
        });
    }

    private boolean matchesUnrecordedAttempt(EscrowRefundAttempt attempt, long userId) {
        return attempt != null && Objects.equals(userId, attempt.getActorUserId()) && "REFUND".equals(attempt.getOperation())
                && attempt.getStatus() == EscrowRefundAttempt.Status.RESERVED && attempt.getFeeBearer() == FeeBearer.PAYER
                && attempt.getDispatchStartedAt() != null && attempt.getStripeTransferReversalId() != null
                && attempt.getPayerDispatchStage() == EscrowRefundAttempt.PayerDispatchStage.REFUND_DISPATCHED;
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
                            Long stripeRefundAmount, Long stripeRefundedBefore, Long residualBefore,
                            EscrowRefundAttempt.PayerDispatchStage stage, String reversalId) {
        static Observed of(EscrowRefundAttempt attempt, RefundEntity refund) {
            return new Observed(attempt.getId(), attempt.getEscrowId(), refund == null ? null : refund.getId(),
                    attempt.getStripePaymentIntentId(), attempt.getCurrency(), refund == null ? null : refund.getStripeRefundId(),
                    attempt.getDispatchStartedAt(), attempt.getUpdatedAt(), attempt.getSettlementAmount(),
                    attempt.getStripeChargeId(), attempt.getStripeTransferId(), attempt.getFeeBearer(),
                    attempt.getRefundSequence(), attempt.getStripeRefundAmount(), attempt.getStripeRefundedBefore(),
                    attempt.getResidualBefore(), attempt.getPayerDispatchStage(), attempt.getStripeTransferReversalId());
        }
    }

    private record EscrowSnapshot(UUID accountId, String destination, String paymentIntentId, String currency,
                                  Long chargeAmount, Long applicationFee, EscrowStatus status) {
        static EscrowSnapshot of(EscrowTransactionEntity escrow, String destination) {
            return new EscrowSnapshot(escrow.getPayeeConnectAccountId(), destination, escrow.getStripePaymentIntentId(),
                    escrow.getCurrency(), escrow.getAmount(), escrow.getApplicationFeeAmount(), escrow.getStatus());
        }
    }
}
