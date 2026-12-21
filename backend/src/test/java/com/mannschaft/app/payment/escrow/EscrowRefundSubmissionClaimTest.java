package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.auth.service.PaymentApprovalActor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 送信担当を決めた後の並行再送は Stripe に進めない。 */
class EscrowRefundSubmissionClaimTest {
    @ParameterizedTest
    @EnumSource(FeeBearer.class)
    void 送信担当は一度だけ取得する(FeeBearer feeBearer) {
        var approvals = mock(EscrowRefundApprovalService.class);
        var attempts = mock(EscrowRefundAttemptRepository.class);
        var charges = mock(ConnectChargeService.class);
        var service = new EscrowRefundSubmissionService(approvals, attempts, charges);
        UUID escrow = UUID.randomUUID(), approval = UUID.randomUUID();
        var actor = new PaymentApprovalActor(1L, "session");
        var request = new EscrowRefundApprovalService.Request(100L, feeBearer, null, null);
        var attempt = EscrowRefundAttempt.builder().escrowId(escrow).operation("REFUND")
                .status(EscrowRefundAttempt.Status.RESERVED).stripePaymentIntentId("pi_original")
                .stripeChargeId("ch_original").stripeTransferId("tr_original").refundSequence(1)
                .settlementAmount(100L).residualBefore(100L).stripeRefundedBefore(0L).feeBearer(feeBearer)
                .payerDispatchStage(feeBearer == FeeBearer.PAYER ? EscrowRefundAttempt.PayerDispatchStage.READY : null).build();
        when(approvals.lockApproved(escrow, approval, request, actor))
                .thenReturn(new EscrowRefundApprovalService.LockedAttempt(attempt, null));
        assertThat(service.claim(escrow, approval, request, actor)).isEqualTo(feeBearer == FeeBearer.PAYER ? EscrowRefundSubmissionService.Claim.PAYER_REVERSAL
                : EscrowRefundSubmissionService.Claim.SINGLE_STEP);
        var started = attempt.getDispatchStartedAt();
        assertThat(started).isNotNull();
        assertThat(attempt.getStatus()).isEqualTo(EscrowRefundAttempt.Status.RESERVED);
        assertThat(service.claim(escrow, approval, request, actor)).isEqualTo(EscrowRefundSubmissionService.Claim.BLOCKED);
        assertThat(attempt.getDispatchStartedAt()).isEqualTo(started);
        verify(attempts, times(1)).saveAndFlush(any());
        verifyNoInteractions(charges);
    }

    @Test
    void 新工程で送金巻戻しを確認するまでは支払者への返金を担当できない() {
        var attempt = EscrowRefundAttempt.builder().escrowId(UUID.randomUUID()).operation("REFUND")
                .status(EscrowRefundAttempt.Status.RESERVED).feeBearer(FeeBearer.PAYER)
                .stripePaymentIntentId("pi_original").stripeChargeId("ch_original")
                .stripeTransferId("tr_original").refundSequence(1).settlementAmount(100L)
                .residualBefore(100L).stripeRefundedBefore(0L).payerDispatchStage(EscrowRefundAttempt.PayerDispatchStage.READY)
                .build();
        attempt.markSending();
        assertThat(attempt.getPayerDispatchStage()).isEqualTo(EscrowRefundAttempt.PayerDispatchStage.REVERSAL_DISPATCHED);
        assertThatThrownBy(attempt::claimPayerRefund).isInstanceOf(IllegalStateException.class);
        attempt.recordPayerReversal("trr_confirmed");
        assertThat(attempt.getStripeTransferReversalId()).isEqualTo("trr_confirmed");
        assertThat(attempt.getPayerDispatchStage()).isEqualTo(EscrowRefundAttempt.PayerDispatchStage.REVERSAL_VERIFIED);
        attempt.claimPayerRefund();
        assertThat(attempt.getPayerDispatchStage()).isEqualTo(EscrowRefundAttempt.PayerDispatchStage.REFUND_DISPATCHED);
        assertThatThrownBy(attempt::claimPayerRefund).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 工程列がない既存の支払者負担返金は外部操作に進まない() {
        var approvals = mock(EscrowRefundApprovalService.class);
        var attempts = mock(EscrowRefundAttemptRepository.class);
        var charges = mock(ConnectChargeService.class);
        var service = new EscrowRefundSubmissionService(approvals, attempts, charges);
        var escrow = UUID.randomUUID();
        var approval = UUID.randomUUID();
        var actor = new PaymentApprovalActor(1L, "session");
        var request = new EscrowRefundApprovalService.Request(100L, FeeBearer.PAYER, null, null);
        var attempt = EscrowRefundAttempt.builder().escrowId(escrow).operation("REFUND")
                .status(EscrowRefundAttempt.Status.RESERVED).feeBearer(FeeBearer.PAYER).build();
        when(approvals.lockApproved(escrow, approval, request, actor))
                .thenReturn(new EscrowRefundApprovalService.LockedAttempt(attempt, null));
        assertThat(service.claim(escrow, approval, request, actor))
                .isEqualTo(EscrowRefundSubmissionService.Claim.BLOCKED);
        verifyNoInteractions(attempts, charges);
    }
}
