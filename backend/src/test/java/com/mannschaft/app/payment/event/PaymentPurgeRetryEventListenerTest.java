package com.mannschaft.app.payment.event;

import com.mannschaft.app.gdpr.event.PaymentPurgeRetryRequestedEvent;
import com.mannschaft.app.gdpr.service.AccountPurgeCompletionService;
import com.mannschaft.app.payment.escrow.EscrowRefundWithdrawalReconciliationService;
import com.mannschaft.app.payment.service.MemberRefundPurgeReconciliationService;
import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class PaymentPurgeRetryEventListenerTest {
    private final MemberRefundPurgeReconciliationService reconciliation = mock(MemberRefundPurgeReconciliationService.class);
    private final EscrowRefundWithdrawalReconciliationService escrowReconciliation =
            mock(EscrowRefundWithdrawalReconciliationService.class);
    private final PaymentPurgeEventListener paymentPurge = mock(PaymentPurgeEventListener.class);
    private final AccountPurgeCompletionService completion = mock(AccountPurgeCompletionService.class);
    private final PaymentPurgeRetryEventListener listener = new PaymentPurgeRetryEventListener(
            reconciliation, escrowReconciliation, paymentPurge, completion);

    @Test
    void 照合と匿名化の完了後に完了を記録する() {
        when(paymentPurge.retryPurge(21L)).thenReturn(true);

        listener.onRetryRequested(new PaymentPurgeRetryRequestedEvent(21L));

        var order = inOrder(reconciliation, escrowReconciliation, paymentPurge, completion);
        order.verify(reconciliation).reconcileForWithdrawal(21L);
        order.verify(escrowReconciliation).reconcileForWithdrawal(21L);
        order.verify(paymentPurge).retryPurge(21L);
        order.verify(completion).markDomainSuccess(21L, "payment");
    }

    @Test
    void 未確定の返金が残る間は完了を記録しない() {
        listener.onRetryRequested(new PaymentPurgeRetryRequestedEvent(22L));

        verify(reconciliation).reconcileForWithdrawal(22L);
        verify(escrowReconciliation).reconcileForWithdrawal(22L);
        verify(paymentPurge).retryPurge(22L);
        verifyNoInteractions(completion);
    }
}
