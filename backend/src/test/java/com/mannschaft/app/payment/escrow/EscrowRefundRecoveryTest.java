package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.auth.service.*;
import com.mannschaft.app.common.*;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.entity.MemberRefundAttemptEntity;
import com.mannschaft.app.payment.repository.MemberRefundAttemptRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.junit.jupiter.params.provider.CsvSource;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 別セッションでの復旧は既存 Stripe 返金を読み取り、外部の再送を行わない。 */
class EscrowRefundRecoveryTest {
    @ParameterizedTest
    @CsvSource({"PAYER,false", "PAYER,true", "PAYEE,false"})
    void 元の実行者は同じ既存返金を再認証して照合できる(FeeBearer bearer, boolean dispatched) {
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
                .status(EscrowRefundAttempt.Status.RESERVED).dispatchStartedAt(java.time.Instant.now())
                .payerDispatchStage(dispatched ? EscrowRefundAttempt.PayerDispatchStage.REFUND_DISPATCHED : null)
                .stripeTransferReversalId(dispatched ? "trr_old" : null).build();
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
        var reversal = new StripePaymentProvider.EscrowReversalDetails("trr_old", "tr_old", 100, "jpy", metadata);
        if (dispatched) {
            when(stripe.retrieveEscrowReversal("tr_old", "trr_old")).thenReturn(reversal);
        } else if (bearer == FeeBearer.PAYER) {
            when(stripe.findEscrowReversal("tr_old", attemptId.toString())).thenReturn(Optional.of(reversal));
        }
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
        assertThat(prepared.operation()).isEqualTo("REFUND_RECOVERY");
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

    @Test
    void 巻戻しだけ成立した試行は元の実行者が再認証した後に同じ返金を一度送信できる() {
        var charges = mock(ConnectChargeService.class);
        var attempts = mock(EscrowRefundAttemptRepository.class);
        var approvals = mock(PaymentApprovalService.class);
        var quotes = mock(EscrowRefundQuoteStore.class);
        var stripe = mock(StripePaymentProvider.class);
        var histories = mock(EscrowRefundReauthorizationRepository.class);
        var refunds = mock(RefundRepository.class);
        var transactions = new TestTransactions();
        var service = new EscrowRefundRecoveryService(charges, attempts, mock(MemberRefundAttemptRepository.class), approvals,
                quotes, mock(NameResolverService.class), stripe, mock(EscrowRefundApprovalService.class), histories, refunds,
                transactions);
        var escrowId = UUID.randomUUID();
        var attemptId = UUID.randomUUID();
        var approvalId = UUID.randomUUID();
        var actor = new PaymentApprovalActor(7L, "session-new");
        var attempt = EscrowRefundAttempt.builder().escrowId(escrowId).actorUserId(actor.userId())
                .operation("REFUND").feeBearer(FeeBearer.PAYER).requestedAmount(100L).currency("JPY")
                .stripeRefundAmount(100L).stripePaymentIntentId("pi_same").stripeChargeId("ch_same")
                .stripeTransferId("tr_same").stripeRefundedBefore(0L).refundSequence(1).settlementAmount(100L)
                .residualBefore(975L).status(EscrowRefundAttempt.Status.RESERVED).dispatchStartedAt(java.time.Instant.now())
                .bindingHash("same-binding").identityHash("same-identity")
                .payerDispatchStage(EscrowRefundAttempt.PayerDispatchStage.REVERSAL_DISPATCHED).build();
        attempt.setId(attemptId);
        var quote = new ConnectChargeService.RefundQuote(escrowId, EscrowStatus.CAPTURED, "JPY", "pi_same", UUID.randomUUID(),
                FeeBearer.PAYER, 100L, 100L, 975L, true, false, false, "REFUND", ScopeKind.USER, 3L,
                EscrowSourceKind.RECRUITMENT, 1L, 2L, 1025L, 50L, ScopeKind.ORG, 4L, "acct_original", 1, "tr_same");
        var charge = new StripePaymentProvider.RefundableCharge("pi_same", "ch_same", 1025, 0, "JPY", "tr_same");
        var reversal = new StripePaymentProvider.EscrowReversalDetails("trr_same", "tr_same", 100, "JPY",
                EscrowRefundRecoveryService.stripeEvidenceMetadata(attempt));
        when(charges.previewRefundForUpdate(eq(escrowId), nullable(Long.class), eq(FeeBearer.PAYER), eq(7L)))
                .thenReturn(quote);
        when(attempts.findActiveForUpdate(eq(escrowId), anyList())).thenReturn(List.of(attempt));
        when(stripe.retrieveRefundableCharge("pi_same")).thenReturn(charge);
        when(stripe.findEscrowReversal("tr_same", attemptId.toString())).thenReturn(Optional.empty(), Optional.of(reversal));
        when(stripe.retrieveEscrowReversal("tr_same", "trr_same")).thenReturn(reversal);
        when(approvals.prepare(any())).thenReturn(approvalId);
        var vault = new com.mannschaft.app.common.token.SecretTokenVault();
        var binding = new PaymentApprovalStore.Binding("7", "session-new", "ESCROW_REFUND_CONTINUE", "ESCROW:" + escrowId,
                attemptId.toString(), 100L, "JPY", vault.hash("same-binding:same-identity:trr_same"), "ORIGINAL_PAYMENT_METHOD");
        when(quotes.require(approvalId, actor, escrowId)).thenReturn(
                new EscrowRefundQuoteStore.Draft(7L, "session-new", escrowId, "tr_same", vault.hash(binding.toString())));
        var history = new java.util.concurrent.atomic.AtomicReference<EscrowRefundReauthorizationEntity>();
        when(histories.saveAndFlush(any())).thenAnswer(invocation -> {
            history.set(invocation.getArgument(0));
            return history.get();
        });
        when(histories.findByApprovalId(approvalId)).thenAnswer(invocation -> Optional.ofNullable(history.get()));
        when(refunds.findByEscrowRefundAttemptId(attemptId)).thenReturn(Optional.of(RefundEntity.builder()
                .stripeRefundId("re_same").escrowRefundAttemptId(attemptId).build()));
        assertThatThrownBy(() -> service.prepare(escrowId, actor)).isInstanceOf(BusinessException.class);
        verify(approvals, never()).prepare(any());
        var prepared = service.prepare(escrowId, actor);
        assertThat(prepared.operation()).isEqualTo("REFUND_CONTINUE");
        assertThat(prepared.stripeRefundAmount()).isEqualTo(100L);
        assertThat(service.currentBinding(escrowId, approvalId, actor)).isEqualTo(binding);
        verify(charges, never()).sendApprovedPayerRefund(any(), any(), any());
        int commitsBeforeSubmission = transactions.commits;
        var expected = new ConnectChargeService.RefundResult(escrowId, EscrowStatus.PARTIALLY_REFUNDED, 100L, 875L);
        when(charges.sendApprovedPayerRefund(attempt, quote, actor.userId())).thenAnswer(invocation -> {
            assertThat(transactions.commits).isEqualTo(commitsBeforeSubmission + 1);
            assertThat(attempt.getPayerDispatchStage()).isEqualTo(EscrowRefundAttempt.PayerDispatchStage.REFUND_DISPATCHED);
            return expected;
        });
        assertThat(service.recover(escrowId, approvalId, actor)).isEqualTo(expected);
        assertThat(history.get().getStripeRefundId()).isEqualTo("re_same");
        verify(approvals).consume(approvalId, binding);
        when(attempts.findByIdForUpdate(attemptId)).thenReturn(Optional.of(attempt));
        when(stripe.resolveTransferIdFromPaymentIntent("pi_same")).thenReturn("tr_same");
        when(stripe.retrieveTransferDestination("tr_same")).thenReturn("acct_original");
        when(refunds.findByStripeRefundId("re_same")).thenReturn(Optional.of(RefundEntity.builder()
                .escrowTransactionId(escrowId).escrowRefundAttemptId(attemptId).stripeRefundId("re_same")
                .refundedByUserId(7L).status(RefundStatus.PENDING).amount(100L).currency("JPY").build()));
        assertThat(service.recover(escrowId, approvalId, actor)).isEqualTo(expected);
        verify(charges, times(1)).sendApprovedPayerRefund(attempt, quote, actor.userId());
        verify(stripe, never()).findEscrowRefund(any(), any());
        verify(stripe, never()).reverseTransfer(anyString(), anyLong(), anyString(), any());
    }

    private static class TestTransactions extends AbstractPlatformTransactionManager {
        private int commits;
        @Override
        protected Object doGetTransaction() { return new Object(); }

        @Override
        protected void doBegin(Object tx, TransactionDefinition definition) {}

        @Override
        protected void doCommit(DefaultTransactionStatus status) { commits++; }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {}
    }
}
