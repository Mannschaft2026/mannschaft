package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class BillingCheckoutDispatchAuthorizationTest {
    @Test void 保存済み試行は異なる操作者またはセッションや承認で送信できない() {
        var attempts = mock(BillingCheckoutAttemptRepository.class);
        var quotes = mock(BillingQuoteRepository.class);
        var service = new BillingCheckoutAttemptTransactionService(mock(BillingQuoteJpaRepository.class), quotes, attempts,
                mock(BillingCheckoutApprovalService.class), mock(PaymentApprovalService.class),
                mock(BillingCheckoutContractRepository.class), mock(BillingCheckoutAccessGuard.class),
                mock(BillingCheckoutCustomerRepository.class), mock(BillingCheckoutPriceRepository.class),
                new ObjectMapper(), Clock.systemUTC(), mock(BillingCheckoutActivationService.class), mock(BillingCheckoutSubscriptionBindingService.class));
        UUID id = UUID.randomUUID(), approval = UUID.randomUUID();
        var scope = mock(BillingCheckoutActorOperations.ScopeSnapshot.class);
        var attempt = BillingCheckoutAttemptEntity.builder().actorId(5L).sessionHash("session-a").approvalId(approval).build();
        when(attempts.findByIdForUpdate(id)).thenReturn(Optional.of(attempt));
        assertThatThrownBy(() -> service.dispatch(id, 6, "session-a", approval, scope)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> service.dispatch(id, 5, "session-b", approval, scope)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> service.dispatch(id, 5, "session-a", UUID.randomUUID(), scope)).isInstanceOf(RuntimeException.class);
        verifyNoInteractions(quotes);
    }
}
