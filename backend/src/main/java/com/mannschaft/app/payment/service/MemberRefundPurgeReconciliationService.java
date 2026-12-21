package com.mannschaft.app.payment.service;

import com.mannschaft.app.common.paging.PageRequests;
import com.mannschaft.app.common.transaction.NonTransactionalEntryGuard;
import com.mannschaft.app.payment.PaymentMethod;
import com.mannschaft.app.payment.PaymentStatus;
import com.mannschaft.app.payment.entity.MemberRefundAttemptEntity;
import com.mannschaft.app.payment.entity.MemberRefundAttemptEntity.Status;
import com.mannschaft.app.payment.repository.MemberRefundAttemptRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.ExplicitRefundDetails;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.RefundableCharge;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 退会者の送信済み会費返金を Stripe の読み取りだけで確認する。 */
@Slf4j
@Service
public class MemberRefundPurgeReconciliationService {
    static final int MAX_ATTEMPTS_PER_RETRY = 25;
    private static final List<Status> PENDING = List.of(Status.SENDING, Status.SUBMITTED);

    private final MemberRefundAttemptRepository attempts;
    private final MemberRefundApprovalService approvals;
    private final StripePaymentProvider stripe;
    private final TransactionTemplate transaction;

    public MemberRefundPurgeReconciliationService(MemberRefundAttemptRepository attempts,
            MemberRefundApprovalService approvals, StripePaymentProvider stripe, PlatformTransactionManager manager) {
        this.attempts = attempts;
        this.approvals = approvals;
        this.stripe = stripe;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public void reconcileForWithdrawal(long userId) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        var pending = attempts.findByActorUserIdAndStatusInOrderByUpdatedAtAscIdAsc(
                userId, PENDING, PageRequests.of(0, MAX_ATTEMPTS_PER_RETRY));
        for (var attempt : pending) {
            var observed = Snapshot.of(attempt);
            try {
                readTerminalEvidence(attempt, observed).ifPresent(refund ->
                        transaction.executeWithoutResult(tx -> apply(observed, refund)));
            } catch (RuntimeException failure) {
                // 他の照合を続ける。消去側が未確定の有無を再評価する。
                log.warn("会費返金の退会照合を保留します: attemptId={}, failureClass={}",
                        observed.id(), failure.getClass().getSimpleName());
            }
        }
    }

    private Optional<ExplicitRefundDetails> readTerminalEvidence(MemberRefundAttemptEntity attempt, Snapshot expected) {
        if (expected.actorId() == null) return Optional.empty();
        Optional<ExplicitRefundDetails> found = switch (expected.status()) {
            case SENDING -> expected.refundId() == null
                    ? stripe.findExplicitRefund(expected.paymentIntent(), MemberRefundSubmissionService.attemptKey(attempt))
                    : Optional.empty();
            case SUBMITTED -> expected.refundId() != null && !expected.refundId().isBlank()
                    ? Optional.ofNullable(stripe.retrieveExplicitRefund(expected.refundId())) : Optional.empty();
            default -> Optional.empty();
        };
        return found.filter(expected::matchesTerminalRefund)
                .filter(refund -> MemberRefundSubmissionService.matchesRefund(attempt, refund))
                .filter(refund -> expected.matchesCharge(stripe.retrieveRefundableCharge(expected.paymentIntent()),
                        "succeeded".equals(refund.status())));
    }

    private void apply(Snapshot expected, ExplicitRefundDetails refund) {
        // 既存送信と同じ escrow → payment → attempt の順序。Stripe の応答待ちに行ロックを持たない。
        var payment = approvals.lockPaymentAndEscrow(expected.paymentId(), expected.itemId());
        var locked = attempts.findForUpdate(expected.id()).orElse(null);
        if (locked == null || !expected.equals(Snapshot.of(locked))
                || !Objects.equals(payment.getStripePaymentIntentId(), expected.paymentIntent())
                || payment.getPaymentMethod() != PaymentMethod.STRIPE
                || !expected.currency().equalsIgnoreCase(payment.getCurrency())) return;

        boolean succeeded = "succeeded".equals(refund.status());
        if (succeeded ? !payment.reconcileFullRefund(refund.refundId()) : payment.getStatus() != PaymentStatus.PAID) {
            return;
        }
        if (locked.getStatus() == Status.SENDING) locked.recordSubmitted(refund.refundId());
        approvals.finishTerminal(locked, succeeded);
    }

    private record Snapshot(UUID id, Long actorId, Long paymentId, Long itemId, Status status, Instant updatedAt,
                            String paymentIntent, String charge, String transfer, String currency, long amount,
                            long captured, long previouslyRefunded, String refundId) {
        static Snapshot of(MemberRefundAttemptEntity attempt) {
            return new Snapshot(attempt.getId(), attempt.getActorUserId(), attempt.getMemberPaymentId(),
                    attempt.getPaymentItemId(), attempt.getStatus(), attempt.getUpdatedAt(),
                    attempt.getStripePaymentIntentId(), attempt.getStripeChargeId(), attempt.getStripeTransferId(),
                    attempt.getCurrency(), attempt.getAmountMinor(), attempt.getCapturedMinor(),
                    attempt.getRefundedMinor(), attempt.getStripeRefundId());
        }

        boolean matchesTerminalRefund(ExplicitRefundDetails refund) {
            return refund.refundId() != null && !refund.refundId().isBlank()
                    && (refundId == null || refundId.equals(refund.refundId()))
                    && ("succeeded".equals(refund.status()) || "failed".equals(refund.status())
                        || "canceled".equals(refund.status()));
        }

        boolean matchesCharge(RefundableCharge current, boolean succeeded) {
            return current != null && paymentIntent.equals(current.paymentIntentId())
                    && charge.equals(current.chargeId()) && Objects.equals(transfer, current.transferId())
                    && currency.equalsIgnoreCase(current.currency()) && captured == current.capturedMinor()
                    && current.refundedMinor() >= previouslyRefunded && current.refundedMinor() <= captured
                    && amount == captured - previouslyRefunded
                    && (!succeeded || current.refundedMinor() == captured);
        }
    }
}
