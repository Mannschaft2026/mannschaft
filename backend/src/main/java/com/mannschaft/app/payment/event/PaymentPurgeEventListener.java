package com.mannschaft.app.payment.event;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.gdpr.event.AccountPurgedEvent;
import com.mannschaft.app.gdpr.service.AccountPurgeCompletionService;
import com.mannschaft.app.payment.service.PaymentApprovalWithdrawalPrivacyService;
import com.mannschaft.app.payment.service.PaymentWithdrawalCleanupService;
import com.mannschaft.app.tournament.fee.TournamentTeamFeeWithdrawalPrivacyService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/** 退会コミット後に決済情報を消去し、決済側のコミット後にGDPRの完了を記録する。 */
@Component
@RequiredArgsConstructor
@Slf4j
public class PaymentPurgeEventListener {
    private final PaymentWithdrawalCleanupService cleanup;
    private final AccountPurgeCompletionService completion;
    private final TournamentTeamFeeWithdrawalPrivacyService tournamentPrivacy;
    private final PaymentApprovalWithdrawalPrivacyService approvalPrivacy;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "退会確定者の決済情報を消去してGDPRの消去期限を守るため")
    @Async("purge-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void on(AccountPurgedEvent event) {
        Long userId = event.getUserId();
        if (retryPurge(userId)) {
            completion.markDomainSuccess(userId, "payment");
        }
    }

    /** 管理者からの再試行では、呼び出し元が処理結果を記録する。 */
    public boolean retryPurge(Long userId) {
        boolean approvalsCleared = clearPaymentApprovals(userId);
        boolean tournamentCleared = clearTournamentApprovals(userId);
        try {
            return cleanup.clearForWithdrawal(userId) && approvalsCleared && tournamentCleared;
        } catch (RuntimeException failure) {
            log.warn("退会者の決済情報を消去できません userId={}, failureClass={}",
                    userId, failure.getClass().getSimpleName());
            return false;
        }
    }

    private boolean clearPaymentApprovals(long userId) {
        try {
            approvalPrivacy.clearForWithdrawal(userId);
            return true;
        } catch (RuntimeException failure) {
            log.warn("退会者の会費承認とカード仮登録を消去できません userId={}, failureClass={}",
                    userId, failure.getClass().getSimpleName());
            return false;
        }
    }

    private boolean clearTournamentApprovals(long userId) {
        try {
            tournamentPrivacy.clearForWithdrawal(userId);
            return true;
        } catch (RuntimeException failure) {
            log.warn("退会者の大会費承認を消去できません userId={}, failureClass={}",
                    userId, failure.getClass().getSimpleName());
            return false;
        }
    }

    public boolean hasUnresolvedRefunds(long userId) {
        return cleanup.hasUnresolvedRefunds(userId);
    }
}
