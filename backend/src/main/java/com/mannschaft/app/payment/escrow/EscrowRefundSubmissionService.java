package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.auth.service.PaymentApprovalActor;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 受取側権限・承認を行ロック下で再照合し、従来の2モードをそのまま実行する。 */
@Service
@RequiredArgsConstructor
public class EscrowRefundSubmissionService {
    private final EscrowRefundApprovalService approvals;
    private final EscrowRefundAttemptRepository attempts;
    private final ConnectChargeService charges;

    /** REFUND の送信担当を Stripe 呼び出しより先に一度だけ確定する。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean claim(UUID escrowId, UUID approvalId, EscrowRefundApprovalService.Request request,
                         PaymentApprovalActor actor) {
        var attempt = approvals.lockApproved(escrowId, approvalId, request, actor).attempt();
        if (!"REFUND".equals(attempt.getOperation()) || attempt.getStatus() == EscrowRefundAttempt.Status.COMPLETED) return true;
        if (attempt.getStatus() != EscrowRefundAttempt.Status.RESERVED || attempt.getDispatchStartedAt() != null) return false;
        attempt.markSending();
        attempts.saveAndFlush(attempt);
        return true;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ConnectChargeService.RefundResult submit(UUID escrowId, UUID approvalId,
            EscrowRefundApprovalService.Request request, PaymentApprovalActor actor) {
        var locked = approvals.lockApproved(escrowId, approvalId, request, actor);
        var attempt = locked.attempt();
        if (attempt.getStatus() == EscrowRefundAttempt.Status.COMPLETED) {
            return new ConnectChargeService.RefundResult(escrowId, attempt.getResultStatus(),
                    attempt.getRefundedAmount(), attempt.getResidualAmount());
        }
        if ("REFUND".equals(attempt.getOperation()) && attempt.getDispatchStartedAt() == null) {
            throw new IllegalStateException("送信担当が確定していません");
        }
        var result = charges.refundInApprovedTransaction(escrowId, attempt.getRequestedAmount(),
                attempt.getFeeBearer(), attempt.getReason(), attempt.getReasonDetail(), actor.userId(), locked.quote(), attempt.getId());
        attempt.complete(result);
        attempts.saveAndFlush(attempt);
        return result;
    }
}
