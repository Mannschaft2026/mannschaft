package com.mannschaft.app.receipt.listener;

import com.mannschaft.app.auth.event.ParentalConsentAccountAnonymizedEvent;
import com.mannschaft.app.auth.event.UserAnonymizedEvent;
import com.mannschaft.app.auth.event.WithdrawalRequestedEvent;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.gdpr.event.AccountPurgedEvent;
import com.mannschaft.app.receipt.repository.ReceiptRecipientDefaultsRepository;
import com.mannschaft.app.receipt.repository.ReceiptManualRequestRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/** 発行済み領収書を保持し、次回入力用の個人情報だけを削除する。 */
@Component
@RequiredArgsConstructor
public class ReceiptRecipientDefaultsAnonymizationListener {
    private final ReceiptRecipientDefaultsRepository repository;
    private final ReceiptManualRequestRepository manualRequestRepository;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS, reason = "退会申請時に宛名入力補助と再送照合記録を消去する")
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onWithdrawalRequested(WithdrawalRequestedEvent event) {
        repository.deleteByRecipientUserId(event.getUserId());
        manualRequestRepository.deleteByRecipientUserId(event.getUserId());
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS, reason = "退会者の匿名化時に宛名入力補助と再送照合を消去し、個人情報の再利用を防ぐため")
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onWithdrawal(UserAnonymizedEvent event) {
        repository.deleteByRecipientUserId(event.getUserId());
        manualRequestRepository.deleteByRecipientUserId(event.getUserId());
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS, reason = "同意失効で匿名化した利用者の宛名入力補助を消去する")
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onParentalConsentExpired(ParentalConsentAccountAnonymizedEvent event) {
        repository.deleteByRecipientUserId(event.getUserId());
        manualRequestRepository.deleteByRecipientUserId(event.getUserId());
    }
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS, reason = "即時消去に失敗した宛名入力補助を強消去時に再消去する")
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onAccountPurged(AccountPurgedEvent event) {
        repository.deleteByRecipientUserId(event.getUserId());
        manualRequestRepository.deleteByRecipientUserId(event.getUserId());
    }
}
