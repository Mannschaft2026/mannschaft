package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.auth.service.PaymentApprovalActor;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 承認済み試行を commit 後、既存の返金処理へ渡す。 */
@Service
@RequiredArgsConstructor
public class EscrowRefundExecutionService {
    private final EscrowRefundApprovalService approvals;
    private final EscrowRefundSubmissionService submission;

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ConnectChargeService.RefundResult execute(UUID escrowId, UUID approvalId,
            EscrowRefundApprovalService.Request request, PaymentApprovalActor actor) {
        approvals.reserve(escrowId, approvalId, request, actor);
        var claim = submission.claim(escrowId, approvalId, request, actor);
        if (claim == EscrowRefundSubmissionService.Claim.BLOCKED) {
            throw new com.mannschaft.app.common.BusinessException(com.mannschaft.app.auth.PaymentApprovalErrorCode.REQUIRED);
        }
        if (claim == EscrowRefundSubmissionService.Claim.PAYER_REVERSAL) {
            submission.sendPayerReversal(escrowId, approvalId, request, actor);
            submission.claimPayerRefund(escrowId, approvalId, request, actor);
        }
        return submission.submit(escrowId, approvalId, request, actor);
    }
}
