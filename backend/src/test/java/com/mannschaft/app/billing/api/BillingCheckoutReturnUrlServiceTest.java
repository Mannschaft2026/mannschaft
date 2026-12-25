package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.EntitlementScopeKind;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class BillingCheckoutReturnUrlServiceTest {
    @Test void 同一試行は同じURLを再生成し期限後は停止する() {
        Instant now = Instant.parse("2026-12-20T00:00:00Z");
        var clock = Clock.fixed(now, ZoneOffset.UTC);
        var attempts = mock(BillingCheckoutAttemptRepository.class);
        var quotes = mock(BillingQuoteJpaRepository.class);
        var keys = mock(BillingReturnSigningKeyProvider.class);
        var nonces = mock(BillingReturnStateNonceRepository.class);
        var key = new BillingReturnSigningKeyProvider.SigningKey("test-key", new byte[32]);
        when(keys.activeKey()).thenReturn(key); when(keys.findByKid("test-key")).thenReturn(Optional.of(key));
        var stateService = new BillingReturnStateService(clock, keys, nonces);
        var service = new BillingCheckoutReturnUrlService(attempts, quotes, stateService, clock, "https://example.test");
        UUID id = UUID.randomUUID(), quote = UUID.randomUUID(), contract = UUID.randomUUID(), approval = UUID.randomUUID(), customer = UUID.randomUUID();
        var attempt = BillingCheckoutAttemptEntity.builder().actorId(5L).sessionHash("same-session").quoteId(quote)
                .contractId(contract).approvalId(approval).status(BillingCheckoutAttemptStatus.RESERVED)
                .createdAt(now.minusSeconds(21 * 3600L)).nextStartAt(Instant.parse("2026-12-31T15:00:00Z")).build();
        when(attempts.findByIdForUpdate(id)).thenReturn(Optional.of(attempt));
        var quoteRow = BillingQuoteEntity.builder().actorId(5L).scopeKind(EntitlementScopeKind.TEAM).scopeId(42L).billingCustomerId(customer).build();
        when(quotes.findByIdAndDeletedAtIsNull(quote)).thenReturn(Optional.of(quoteRow));
        var dispatch = new BillingCheckoutAttemptTransactionService.Dispatch(id, contract, quote, approval, customer,
                EntitlementScopeKind.TEAM.name(), 42L, "cus_fixed", "price_fixed", "txr_fixed", "消費税", 1000,
                852L, 3300L, "JPY", Instant.parse("2026-12-31T15:00:00Z"), now.plusSeconds(7200), "プラン", null);
        var first = service.urls(dispatch, 5, "same-session");
        assertThat(service.urls(dispatch, 5, "same-session")).isEqualTo(first);
        verify(nonces, times(2)).register(anyString(), any(), eq(5L), eq(EntitlementScopeKind.TEAM), eq(42L), any());
        assertThatThrownBy(() -> service.urls(dispatch, 5, "different-session")).isInstanceOf(RuntimeException.class);
        var laterClock = Clock.fixed(now.plusSeconds(7201), ZoneOffset.UTC);
        var later = new BillingCheckoutReturnUrlService(attempts, quotes, new BillingReturnStateService(laterClock, keys, nonces), laterClock, "https://example.test");
        assertThatThrownBy(() -> later.urls(dispatch, 5, "same-session")).isInstanceOf(RuntimeException.class);
    }
}
