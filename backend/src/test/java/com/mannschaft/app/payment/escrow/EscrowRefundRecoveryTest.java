package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.auth.service.*;
import com.mannschaft.app.common.*;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.entity.MemberRefundAttemptEntity;
import com.mannschaft.app.payment.repository.MemberRefundAttemptRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import org.junit.jupiter.params.ParameterizedTest;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.junit.jupiter.params.provider.EnumSource;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 別セッションでの復旧は既存 Stripe 返金を読み取り、外部の再送を行わない。 */
class EscrowRefundRecoveryTest {
    @ParameterizedTest
    @EnumSource(FeeBearer.class)
    void 元の実行者は同じ既存返金を再認証して照合できる(FeeBearer bearer) {
        var charges = mock(ConnectChargeService.class);
        var attempts = mock(EscrowRefundAttemptRepository.class);
        var members = mock(MemberRefundAttemptRepository.class);
        var approvals = mock(PaymentApprovalService.class);
        var quotes = mock(EscrowRefundQuoteStore.class);
        var names = mock(NameResolverService.class);
        var stripe = mock(StripePaymentProvider.class);
        var originals = mock(EscrowRefundApprovalService.class);
        var histories = mock(EscrowRefundReauthorizationRepository.class);
        var refunds = mock(RefundRepository.class);
        var transactions = new TestTransactions();
        var target = new EscrowRefundRecoveryService(charges, attempts, members, approvals, quotes, names, stripe, originals, histories, refunds, transactions);
        var proxy = new ProxyFactory(target);
        var interceptor = new TransactionInterceptor();
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        interceptor.setTransactionManager(transactions);
        proxy.addAdvice(interceptor);
        var service = (EscrowRefundRecoveryService) proxy.getProxy();
        UUID escrow = UUID.randomUUID(), attemptId = UUID.randomUUID(), account = UUID.randomUUID(), newApproval = UUID.randomUUID();
        var actor = new PaymentApprovalActor(7L, "new-session");
        long stripeAmount = bearer == FeeBearer.PAYER ? 100L : 105L;
        var attempt = EscrowRefundAttempt.builder().escrowId(escrow).actorUserId(7L).sessionHash("old-session")
                .operation("REFUND").feeBearer(bearer).requestedAmount(100L).currency("JPY")
                .stripeRefundAmount(stripeAmount).stripePaymentIntentId("pi_old").stripeChargeId("ch_old")
                .stripeTransferId("tr_old").stripeRefundedBefore(0L).refundSequence(1).settlementAmount(100L).residualBefore(975L)
                .status(EscrowRefundAttempt.Status.RESERVED).dispatchStartedAt(java.time.Instant.now()).build();
        attempt.setId(attemptId);
        var quote = new ConnectChargeService.RefundQuote(escrow, EscrowStatus.CAPTURED, "JPY", "pi_old", account,
                bearer, 100L, stripeAmount, 975L, bearer == FeeBearer.PAYER, bearer == FeeBearer.PAYEE,
                bearer == FeeBearer.PAYEE, "REFUND", ScopeKind.USER, 3L, EscrowSourceKind.RECRUITMENT,
                1L, 2L, 1025L, 50L, ScopeKind.ORG, 4L, "acct_original", 1, "tr_old");
        when(charges.previewRefundForUpdate(escrow, 100L, bearer, 7L)).thenReturn(quote.withTransferId(null));
        when(charges.verifyRefundTransfer(any(), eq("tr_old"))).thenReturn(quote);
        when(attempts.findActiveForUpdate(eq(escrow), anyList())).thenReturn(List.of(attempt));
        when(members.existsActiveForEscrow(escrow, MemberRefundAttemptEntity.Status.FAILED)).thenReturn(false);
        when(stripe.retrieveRefundableCharge("pi_old")).thenReturn(new StripePaymentProvider.RefundableCharge("pi_old", "ch_old", 1025, stripeAmount, "jpy", "tr_old"));
        var metadata = Map.of("mannschaftEscrowRefundAttempt", attemptId.toString(), "mannschaftEscrowId", escrow.toString(),
                "mannschaftRefundActor", "7", "mannschaftFeeBearer", bearer.name(), "mannschaftRefundSequence", "1");
        when(stripe.findEscrowRefund("pi_old", attemptId.toString())).thenReturn(Optional.of(
                new StripePaymentProvider.EscrowRefundDetails("re_old", "succeeded", "pi_old", "ch_old", stripeAmount,
                        "jpy", bearer == FeeBearer.PAYEE ? "trr_payee" : null, metadata)));
        if (bearer == FeeBearer.PAYER) when(stripe.findEscrowReversal("tr_old", attemptId.toString())).thenReturn(Optional.of(
                new StripePaymentProvider.EscrowReversalDetails("trr_old", "tr_old", 100, "jpy", metadata)));
        else when(stripe.retrieveEscrowReversal("tr_old", "trr_payee")).thenReturn(
                new StripePaymentProvider.EscrowReversalDetails("trr_payee", "tr_old", 100, "jpy", Map.of()));
        when(approvals.prepare(any())).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            return newApproval;
        });
        when(names.resolveUserDisplayName(3L)).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return "支払者名";
        });
        when(names.resolveScopeName("ORGANIZATION", 4L)).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return "受取組織名";
        });
        if (bearer == FeeBearer.PAYEE) {
            assertThatThrownBy(() -> service.prepare(escrow, actor)).isInstanceOf(BusinessException.class);
            verify(approvals, never()).prepare(any());
            verify(stripe, never()).createConnectRefund(anyString(), anyLong(), anyString(), anyBoolean(), anyBoolean(), anyString(), any());
            verify(stripe, never()).reverseTransfer(anyString(), anyLong(), anyString(), any());
            return;
        }
        var prepared = service.prepare(escrow, actor);
        assertThat(prepared.transactionId()).isEqualTo(newApproval);
        assertThat(prepared.payerName()).isEqualTo("支払者名");
        assertThat(prepared.payeeName()).isEqualTo("受取組織名");
        verify(stripe, never()).createConnectRefund(anyString(), anyLong(), anyString(), anyBoolean(), anyBoolean(), anyString(), any());
        verify(stripe, never()).reverseTransfer(anyString(), anyLong(), anyString(), any());

        when(stripe.findEscrowRefund("pi_old", attemptId.toString())).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.prepare(escrow, actor)).isInstanceOf(BusinessException.class);
        verify(stripe, never()).createConnectRefund(anyString(), anyLong(), anyString(), anyBoolean(), anyBoolean(), anyString(), any());
        verify(stripe, never()).reverseTransfer(anyString(), anyLong(), anyString(), any());

        clearInvocations(stripe);
        assertThatThrownBy(() -> service.prepare(escrow, new PaymentApprovalActor(8L, "other-session")))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(stripe);
    }

    private static class TestTransactions extends AbstractPlatformTransactionManager {
        @Override
        protected Object doGetTransaction() { return new Object(); }

        @Override
        protected void doBegin(Object tx, TransactionDefinition definition) {}

        @Override
        protected void doCommit(DefaultTransactionStatus status) {}

        @Override
        protected void doRollback(DefaultTransactionStatus status) {}
    }
}
