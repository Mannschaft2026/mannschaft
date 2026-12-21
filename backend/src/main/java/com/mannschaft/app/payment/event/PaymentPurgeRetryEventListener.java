package com.mannschaft.app.payment.event;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.gdpr.event.PaymentPurgeRetryRequestedEvent;
import com.mannschaft.app.gdpr.service.AccountPurgeCompletionService;
import com.mannschaft.app.payment.escrow.EscrowRefundWithdrawalReconciliationService;
import com.mannschaft.app.payment.service.MemberRefundPurgeReconciliationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/** 受付コミット後に会費・エスクロー返金を照合し、決済ドメインの退会処理を再試行する。 */
@Component
@RequiredArgsConstructor
@Slf4j
public class PaymentPurgeRetryEventListener {
    private final MemberRefundPurgeReconciliationService reconciliation;
    private final EscrowRefundWithdrawalReconciliationService escrowReconciliation;
    private final PaymentPurgeEventListener paymentPurge;
    private final AccountPurgeCompletionService completion;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "未確定の返金を照合して退会者の再認証情報を消去するため")
    @Async("purge-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onRetryRequested(PaymentPurgeRetryRequestedEvent event) {
        Long userId = event.getUserId();
        try {
            reconciliation.reconcileForWithdrawal(userId);
            escrowReconciliation.reconcileForWithdrawal(userId);
            if (paymentPurge.retryPurge(userId)) {
                completion.markDomainSuccess(userId, "payment");
            }
        } catch (RuntimeException failure) {
            log.warn("決済の退会処理を再試行できません userId={}, failureClass={}",
                    userId, failure.getClass().getSimpleName());
        }
    }
}
