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

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ConnectChargeService.RefundResult submit(UUID escrowId, UUID approvalId,
            EscrowRefundApprovalService.Request request, PaymentApprovalActor actor) {
        var locked = approvals.lockApproved(escrowId, approvalId, request, actor);
        var attempt = locked.attempt();
        if (attempt.getStatus() == EscrowRefundAttempt.Status.COMPLETED) {
            return new ConnectChargeService.RefundResult(escrowId, attempt.getResultStatus(),
                    attempt.getRefundedAmount(), attempt.getResidualAmount());
        }
        var result = charges.refundInApprovedTransaction(escrowId, attempt.getRequestedAmount(),
                attempt.getFeeBearer(), attempt.getReason(), attempt.getReasonDetail(), actor.userId(), locked.quote());
        attempt.complete(result);
        attempts.saveAndFlush(attempt);
        return result;
    }
}
