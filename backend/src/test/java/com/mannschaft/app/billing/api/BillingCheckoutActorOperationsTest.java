package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.service.UserOperationGuard;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.ScopeMemberCountService;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class BillingCheckoutActorOperationsTest {
    @Test
    void 現役利用者のロック内で人数と代表組織を読み取って取引へ渡す() {
        var users = mock(UserOperationGuard.class);
        var quotes = mock(BillingQuoteRepository.class);
        var attempts = mock(BillingCheckoutAttemptRepository.class);
        var guard = mock(BillingCheckoutAccessGuard.class);
        var counts = mock(ScopeMemberCountService.class);
        var organizations = mock(BillingTenantOrganizationResolver.class);
        var transactions = mock(BillingCheckoutAttemptTransactionService.class);
        var operations = new BillingCheckoutActorOperations(users, quotes, attempts, guard, counts, organizations, transactions);
        UUID quoteId = UUID.randomUUID();
        UUID approval = UUID.randomUUID();
        var quote = mock(BillingQuoteSnapshot.class);
        when(quote.actorId()).thenReturn(5L);
        when(quote.quoteId()).thenReturn(quoteId);
        when(quote.scopeKind()).thenReturn(EntitlementScopeKind.TEAM);
        when(quote.scopeId()).thenReturn(42L);
        when(quotes.findById(quoteId)).thenReturn(Optional.of(quote));
        when(counts.countActiveMembers(EntitlementScopeKind.TEAM, 42L)).thenReturn(17);
        when(organizations.resolveForCreate(EntitlementScopeKind.TEAM, 42L)).thenReturn(8L);
        when(users.withActiveUser(eq(5L), any())).thenAnswer(invocation -> {
            Supplier<?> operation = invocation.getArgument(1);
            return operation.get();
        });
        when(transactions.reserve(eq(5L), eq("session"), eq(quoteId), eq(approval), eq(approval.toString()), any()))
                .thenAnswer(invocation -> {
                    BillingCheckoutActorOperations.ScopeSnapshot scope = invocation.getArgument(5);
                    assertThat(scope.quoteId()).isEqualTo(quoteId);
                    assertThat(scope.kind()).isEqualTo(EntitlementScopeKind.TEAM);
                    assertThat(scope.scopeId()).isEqualTo(42L);
                    assertThat(scope.memberCount()).isEqualTo(17);
                    assertThat(scope.organizationId()).isEqualTo(8L);
                    return new BillingCheckoutAttemptTransactionService.Reservation(UUID.randomUUID(), UUID.randomUUID(),
                            BillingCheckoutAttemptStatus.RESERVED, false);
                });

        assertThat(operations.reserve(5L, "session", quoteId, approval, approval.toString())).isNotNull();
        verify(users).withActiveUser(eq(5L), any());
        verify(guard).check(5L, EntitlementScopeKind.TEAM, 42L);
    }

    @Test
    void 他の利用者の試行は外部読取りや取引より前に拒否する() {
        var users = mock(UserOperationGuard.class);
        var quotes = mock(BillingQuoteRepository.class);
        var attempts = mock(BillingCheckoutAttemptRepository.class);
        var guard = mock(BillingCheckoutAccessGuard.class);
        var counts = mock(ScopeMemberCountService.class);
        var organizations = mock(BillingTenantOrganizationResolver.class);
        var transactions = mock(BillingCheckoutAttemptTransactionService.class);
        var operations = new BillingCheckoutActorOperations(users, quotes, attempts, guard, counts, organizations, transactions);
        UUID attemptId = UUID.randomUUID();
        when(users.withActiveUser(eq(5L), any())).thenAnswer(invocation -> {
            Supplier<?> operation = invocation.getArgument(1);
            return operation.get();
        });
        when(attempts.findById(attemptId)).thenReturn(Optional.of(
                BillingCheckoutAttemptEntity.builder().actorId(6L).build()));

        assertThatThrownBy(() -> operations.dispatch(attemptId, 5L, "session", UUID.randomUUID()))
                .isInstanceOf(RuntimeException.class);
        verifyNoInteractions(quotes, guard, counts, organizations, transactions);
    }
}
