package com.mannschaft.app.payment.service;

import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.payment.entity.MemberRefundAttemptEntity.Status;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 永続予約の commit 後に、同じ Charge・額・冪等キーを Stripe に送る。 */
@Service
@RequiredArgsConstructor
public class MemberRefundExecutionService {
    private final MemberRefundApprovalService approvals;
    private final MemberRefundSubmissionService submission;

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public MemberRefundApprovalService.Reservation execute(MemberRefundApprovalService.Scope scope, Long scopeId,
            Long itemId, Long paymentId, UUID approvalId, PaymentApprovalActor actor) {
        // REQUIRES_NEW の commit 完了前には Stripe の書込みへ進まない。
        var reservation = approvals.reserve(scope, scopeId, itemId, paymentId, approvalId, actor);
        if (reservation.status() == Status.SUCCEEDED || reservation.status() == Status.FAILED) {
            return reservation;
        }
        submission.claim(scope, scopeId, itemId, paymentId, approvalId, actor);
        return submission.submit(scope, scopeId, itemId, paymentId, approvalId, actor);
    }
}
