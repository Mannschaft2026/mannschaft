package com.mannschaft.app.receipt.listener;

import com.mannschaft.app.auth.event.ParentalConsentAccountAnonymizedEvent;
import com.mannschaft.app.auth.event.UserAnonymizedEvent;
import com.mannschaft.app.auth.event.WithdrawalRequestedEvent;
import com.mannschaft.app.gdpr.event.AccountPurgedEvent;
import com.mannschaft.app.receipt.repository.ReceiptRecipientDefaultsRepository;
import com.mannschaft.app.receipt.repository.ReceiptManualRequestRepository;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.annotation.Async;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import static org.assertj.core.api.Assertions.assertThat;

import static org.mockito.Mockito.*;

class ReceiptRecipientDefaultsAnonymizationListenerTest {
    @Test
    void eachAnonymizationPathDeletesOnlyTheRecipientsDefaults() {
        var repository = mock(ReceiptRecipientDefaultsRepository.class);
        var manualRequests = mock(ReceiptManualRequestRepository.class);
        var listener = new ReceiptRecipientDefaultsAnonymizationListener(repository, manualRequests);
        listener.onWithdrawalRequested(new WithdrawalRequestedEvent(4L, "user@example.invalid"));
        listener.onWithdrawal(new UserAnonymizedEvent(1L, "user@example.invalid"));
        listener.onParentalConsentExpired(new ParentalConsentAccountAnonymizedEvent(2L));
        listener.onAccountPurged(new AccountPurgedEvent(3L, "hash"));
        verify(repository).deleteByRecipientUserId(4L);
        verify(repository).deleteByRecipientUserId(1L);
        verify(repository).deleteByRecipientUserId(2L);
        verify(repository).deleteByRecipientUserId(3L);
        verify(manualRequests).deleteByRecipientUserId(4L);
        verify(manualRequests).deleteByRecipientUserId(1L);
        verify(manualRequests).deleteByRecipientUserId(2L);
        verify(manualRequests).deleteByRecipientUserId(3L);
        verifyNoMoreInteractions(repository, manualRequests);
    }
    @Test
    void withdrawalRequestIsHandledSynchronouslyAfterCommitInNewTransaction() throws Exception {
        var method = ReceiptRecipientDefaultsAnonymizationListener.class
                .getMethod("onWithdrawalRequested", WithdrawalRequestedEvent.class);
        assertThat(method.getAnnotation(TransactionalEventListener.class).phase()).isEqualTo(TransactionPhase.AFTER_COMMIT);
        assertThat(method.getAnnotation(Transactional.class).propagation()).isEqualTo(Propagation.REQUIRES_NEW);
        assertThat(method.getAnnotation(Async.class)).isNull();
        assertThat(ReceiptRecipientDefaultsAnonymizationListener.class.getAnnotation(Async.class)).isNull();
    }
}
