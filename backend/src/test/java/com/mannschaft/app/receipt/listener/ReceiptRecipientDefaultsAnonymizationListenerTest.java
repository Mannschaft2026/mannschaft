package com.mannschaft.app.receipt.listener;

import com.mannschaft.app.auth.event.ParentalConsentAccountAnonymizedEvent;
import com.mannschaft.app.auth.event.UserAnonymizedEvent;
import com.mannschaft.app.gdpr.event.AccountPurgedEvent;
import com.mannschaft.app.receipt.repository.ReceiptRecipientDefaultsRepository;
import com.mannschaft.app.receipt.repository.ReceiptManualRequestRepository;
import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.*;

class ReceiptRecipientDefaultsAnonymizationListenerTest {
    @Test
    void eachAnonymizationPathDeletesOnlyTheRecipientsDefaults() {
        var repository = mock(ReceiptRecipientDefaultsRepository.class);
        var manualRequests = mock(ReceiptManualRequestRepository.class);
        var listener = new ReceiptRecipientDefaultsAnonymizationListener(repository, manualRequests);
        listener.onWithdrawal(new UserAnonymizedEvent(1L, "user@example.invalid"));
        listener.onParentalConsentExpired(new ParentalConsentAccountAnonymizedEvent(2L));
        listener.onAccountPurged(new AccountPurgedEvent(3L, "hash"));
        verify(repository).deleteByRecipientUserId(1L);
        verify(repository).deleteByRecipientUserId(2L);
        verify(repository).deleteByRecipientUserId(3L);
        verify(manualRequests).deleteByRecipientUserId(1L);
        verify(manualRequests).deleteByRecipientUserId(2L);
        verify(manualRequests).deleteByRecipientUserId(3L);
        verifyNoMoreInteractions(repository, manualRequests);
    }
}
