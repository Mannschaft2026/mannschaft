package com.mannschaft.app.payment.service;

import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.PaymentErrorCode;
import com.mannschaft.app.payment.entity.MemberRefundAttemptEntity;
import com.mannschaft.app.payment.repository.MemberRefundAttemptRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 試行行と元決済をロックして Stripe への送信を直列化する。 */
@Service
@RequiredArgsConstructor
public class MemberRefundSubmissionService {
    private final MemberRefundApprovalService approvals;
    private final MemberRefundAttemptRepository attempts;
    private final StripePaymentProvider stripe;

    /** 初回のみ現在の Stripe 残額を再確認してから送信中を確定する。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void claim(MemberRefundApprovalService.Scope scope, Long scopeId, Long itemId, Long paymentId,
                      UUID approvalId, PaymentApprovalActor actor) {
        var attempt = approvals.lockApprovedAttempt(scope, scopeId, itemId, paymentId, approvalId, actor);
        if (attempt.getStatus() != MemberRefundAttemptEntity.Status.RESERVED) return;
        var current = stripe.retrieveRefundableCharge(attempt.getStripePaymentIntentId());
        if (!attempt.getStripeChargeId().equals(current.chargeId())
                || !attempt.getCapturedMinor().equals(current.capturedMinor())
                || !attempt.getRefundedMinor().equals(current.refundedMinor())
                || !attempt.getCurrency().equalsIgnoreCase(current.currency())
                || !java.util.Objects.equals(attempt.getStripeTransferId(), current.transferId())
                || attempt.getAmountMinor() != current.remainingMinor()) {
            throw new BusinessException(com.mannschaft.app.auth.PaymentApprovalErrorCode.REQUIRED);
        }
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
            // 通信後に DB が rollback しても同一試行IDのキーで Stripe の結果を照合する。
            var refund = stripe.createExplicitRefund(attempt.getStripePaymentIntentId(), attempt.getAmountMinor(), paymentId,
                    attempt.getActorUserId(), "member-refund-" + attempt.getId());
            if (refund.refundId() == null || refund.refundId().isBlank() || refund.status() == null
                    || refund.status().isBlank()) throw new BusinessException(PaymentErrorCode.STRIPE_API_ERROR);
            // pending/succeeded/failed は同じ受付扱い。確定・失敗は Stripe の正本と Webhook で解決する。
            attempt.recordSubmitted(refund.refundId());
            attempts.saveAndFlush(attempt);
        }
        return new MemberRefundApprovalService.Reservation(attempt.getId(), attempt.getStripeChargeId(),
                attempt.getAmountMinor(), attempt.getStripeRefundId(), attempt.getStatus());
    }
}
