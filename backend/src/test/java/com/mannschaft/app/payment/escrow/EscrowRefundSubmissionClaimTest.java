package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.auth.service.PaymentApprovalActor;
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
                .settlementAmount(100L).residualBefore(100L).stripeRefundedBefore(0L).build();
        when(approvals.lockApproved(escrow, approval, request, actor))
                .thenReturn(new EscrowRefundApprovalService.LockedAttempt(attempt, null));
        assertThat(service.claim(escrow, approval, request, actor)).isTrue();
        var started = attempt.getDispatchStartedAt();
        assertThat(started).isNotNull();
        assertThat(attempt.getStatus()).isEqualTo(EscrowRefundAttempt.Status.RESERVED);
        assertThat(service.claim(escrow, approval, request, actor)).isFalse();
        assertThat(attempt.getDispatchStartedAt()).isEqualTo(started);
        verify(attempts, times(1)).saveAndFlush(any());
        verifyNoInteractions(charges);
    }
}
