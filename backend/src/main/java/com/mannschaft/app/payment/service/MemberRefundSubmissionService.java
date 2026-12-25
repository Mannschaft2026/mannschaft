package com.mannschaft.app.payment.service;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.PaymentErrorCode;
import com.mannschaft.app.payment.PaymentStatus;
import com.mannschaft.app.payment.entity.MemberRefundAttemptEntity;
import com.mannschaft.app.payment.repository.MemberPaymentRepository;
import com.mannschaft.app.payment.repository.MemberRefundAttemptRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 試行行と元決済をロックし、Stripe の同じ返金と照合する。 */
@Service
@RequiredArgsConstructor
public class MemberRefundSubmissionService {
    private final MemberRefundApprovalService approvals;
    private final MemberRefundAttemptRepository attempts;
    private final MemberPaymentRepository payments;
    private final StripePaymentProvider stripe;

    /** 初回のみ現在の Stripe 残額を再確認してから送信中を確定する。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void claim(MemberRefundApprovalService.Scope scope, Long scopeId, Long itemId, Long paymentId,
                      UUID approvalId, PaymentApprovalActor actor) {
        var attempt = approvals.lockApprovedAttempt(scope, scopeId, itemId, paymentId, approvalId, actor);
        if (attempt.getStatus() != MemberRefundAttemptEntity.Status.RESERVED) return;
        requireUnchangedCharge(attempt);
        attempt.markSending();
        attempts.saveAndFlush(attempt);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public MemberRefundApprovalService.Reservation submit(MemberRefundApprovalService.Scope scope, Long scopeId,
            Long itemId, Long paymentId, UUID approvalId, PaymentApprovalActor actor) {
        var attempt = approvals.lockApprovedAttempt(scope, scopeId, itemId, paymentId, approvalId, actor);
        if (attempt.getStatus() == MemberRefundAttemptEntity.Status.RESERVED) {
            throw new IllegalStateException("返金送信前の残額確認が完了していません");
        }
        if (attempt.getStatus() == MemberRefundAttemptEntity.Status.SENDING) {
            // 応答消失後は同じ metadata の既存 Refund を先に探す。見つからなければ残額を再確認する。
            var existing = stripe.findExplicitRefund(attempt.getStripePaymentIntentId(), attemptKey(attempt));
            String refundId;
            if (existing.isPresent()) {
                requireMatching(attempt, existing.get());
                refundId = existing.get().refundId();
            } else {
                var payment = payments.findForRefundUpdate(paymentId, itemId)
                        .orElseThrow(() -> new BusinessException(PaymentErrorCode.PAYMENT_NOT_FOUND));
                if (payment.getStatus() != PaymentStatus.PAID) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
                requireUnchangedCharge(attempt);
                var refund = stripe.createExplicitRefund(attempt.getStripePaymentIntentId(), attempt.getAmountMinor(), paymentId,
                        attempt.getActorUserId(), attemptKey(attempt));
                if (refund.refundId() == null || refund.refundId().isBlank() || refund.status() == null
                        || refund.status().isBlank()) throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
                refundId = refund.refundId();
            }
            attempt.recordSubmitted(refundId);
            attempts.saveAndFlush(attempt);
        }
        if (attempt.getStatus() == MemberRefundAttemptEntity.Status.SUBMITTED) {
            var refund = stripe.retrieveExplicitRefund(attempt.getStripeRefundId());
            requireMatching(attempt, refund);
            if ("succeeded".equals(refund.status())) {
                var payment = payments.findForRefundUpdate(paymentId, itemId)
                        .orElseThrow(() -> new BusinessException(PaymentErrorCode.PAYMENT_NOT_FOUND));
                if (payment.getStatus() == PaymentStatus.PAID) {
                    payment.markAsRefunded(refund.refundId());
                    payments.save(payment);
                } else if (payment.getStatus() != PaymentStatus.REFUNDED
                        || !Objects.equals(payment.getStripeRefundId(), refund.refundId())) {
                    throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
                }
                approvals.finishTerminal(attempt, true);
                attempts.saveAndFlush(attempt);
            } else if ("failed".equals(refund.status()) || "canceled".equals(refund.status())) {
                approvals.finishTerminal(attempt, false);
                attempts.saveAndFlush(attempt);
            } else if (!"pending".equals(refund.status()) && !"requires_action".equals(refund.status())) {
                throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
            }
        }
        return new MemberRefundApprovalService.Reservation(attempt.getId(), attempt.getStripeChargeId(),
                attempt.getAmountMinor(), attempt.getStripeRefundId(), attempt.getStatus());
    }

    private void requireUnchangedCharge(MemberRefundAttemptEntity attempt) {
        var current = stripe.retrieveRefundableCharge(attempt.getStripePaymentIntentId());
        if (!attempt.getStripeChargeId().equals(current.chargeId())
                || !attempt.getCapturedMinor().equals(current.capturedMinor())
                || !attempt.getRefundedMinor().equals(current.refundedMinor())
                || !attempt.getCurrency().equalsIgnoreCase(current.currency())
                || !Objects.equals(attempt.getStripeTransferId(), current.transferId())
                || attempt.getAmountMinor() != current.remainingMinor()) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
    }

    private void requireMatching(MemberRefundAttemptEntity attempt, StripePaymentProvider.ExplicitRefundDetails refund) {
        if (!matchesRefund(attempt, refund)) throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
    }

    static boolean matchesRefund(MemberRefundAttemptEntity attempt, StripePaymentProvider.ExplicitRefundDetails refund) {
        return attempt.getStripePaymentIntentId().equals(refund.paymentIntentId())
                && attempt.getStripeChargeId().equals(refund.chargeId())
                && attempt.getAmountMinor() == refund.amountMinor()
                && attempt.getCurrency().equalsIgnoreCase(refund.currency())
                && attemptKey(attempt).equals(refund.attemptKey())
                && attempt.getMemberPaymentId().toString().equals(refund.memberPaymentId())
                && attempt.getActorUserId() != null && attempt.getActorUserId().toString().equals(refund.refundedBy());
    }

    static String attemptKey(MemberRefundAttemptEntity attempt) { return "member-refund-" + attempt.getId(); }
}
