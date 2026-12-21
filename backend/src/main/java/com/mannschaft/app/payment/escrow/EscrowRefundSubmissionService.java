package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.auth.service.PaymentApprovalActor;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 外部操作ごとに、現在の権限と元の承認を行ロック下で照合する。 */
@Service
@RequiredArgsConstructor
public class EscrowRefundSubmissionService {
    enum Claim { BLOCKED, SINGLE_STEP, PAYER_REVERSAL }
    private final EscrowRefundApprovalService approvals;
    private final EscrowRefundAttemptRepository attempts;
    private final ConnectChargeService charges;

    /** REFUND の送信担当を Stripe 呼び出しより先に一度だけ確定する。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Claim claim(UUID escrowId, UUID approvalId, EscrowRefundApprovalService.Request request,
                         PaymentApprovalActor actor) {
        var attempt = approvals.lockApproved(escrowId, approvalId, request, actor).attempt();
        if (!"REFUND".equals(attempt.getOperation()) || attempt.getStatus() == EscrowRefundAttempt.Status.COMPLETED) {
            return Claim.SINGLE_STEP;
        }
        boolean twoStage = attempt.getFeeBearer() == FeeBearer.PAYER;
        if (attempt.getStatus() != EscrowRefundAttempt.Status.RESERVED || attempt.getDispatchStartedAt() != null
                || (twoStage && attempt.getPayerDispatchStage() != EscrowRefundAttempt.PayerDispatchStage.READY)) {
            return Claim.BLOCKED;
        }
        attempt.markSending();
        attempts.saveAndFlush(attempt);
        return twoStage ? Claim.PAYER_REVERSAL : Claim.SINGLE_STEP;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void sendPayerReversal(UUID escrowId, UUID approvalId, EscrowRefundApprovalService.Request request,
            PaymentApprovalActor actor) {
        var locked = approvals.lockApproved(escrowId, approvalId, request, actor);
        var attempt = locked.attempt();
        attempt.recordPayerReversal(charges.reverseApprovedPayerTransfer(attempt, locked.quote()));
        attempts.saveAndFlush(attempt);
    }

    /** Stripe への送信より先に担当を commit する。以降の結果不明は読取照合に限定する。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void claimPayerRefund(UUID escrowId, UUID approvalId, EscrowRefundApprovalService.Request request,
            PaymentApprovalActor actor) {
        var attempt = approvals.lockApproved(escrowId, approvalId, request, actor).attempt();
        attempt.claimPayerRefund();
        attempts.saveAndFlush(attempt);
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
        var result = "REFUND".equals(attempt.getOperation()) && attempt.getFeeBearer() == FeeBearer.PAYER
                ? charges.sendApprovedPayerRefund(attempt, locked.quote(), actor.userId())
                : charges.refundInApprovedTransaction(escrowId, attempt.getRequestedAmount(), attempt.getFeeBearer(),
                        attempt.getReason(), attempt.getReasonDetail(), actor.userId(), locked.quote(), attempt.getId());
        attempt.complete(result);
        attempts.saveAndFlush(attempt);
        return result;
    }
}
