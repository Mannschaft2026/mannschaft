package com.mannschaft.app.payment.escrow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.*;
import com.mannschaft.app.common.*;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.repository.MemberRefundAttemptRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import org.junit.jupiter.params.ParameterizedTest;
import org.springframework.transaction.PlatformTransactionManager;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 復旧後の応答喪失でも元の再認証と返金結果へ収束する。 */
class EscrowRefundRecoveryReplayTest {
    @ParameterizedTest
    @CsvSource({"PAYER,false", "PAYER,true", "PAYEE,false"})
    @SuppressWarnings("unchecked")
    void 同じ再認証で復旧済み結果をStripe書込みなしに再取得する(FeeBearer bearer, boolean legacy) {
        var charges = mock(ConnectChargeService.class);
        var attempts = mock(EscrowRefundAttemptRepository.class);
        var members = mock(MemberRefundAttemptRepository.class);
        var approvals = mock(PaymentApprovalService.class);
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        var quotes = new EscrowRefundQuoteStore(redis, new ObjectMapper());
        var names = mock(NameResolverService.class);
        var stripe = mock(StripePaymentProvider.class);
        var originals = mock(EscrowRefundApprovalService.class);
        var histories = mock(EscrowRefundReauthorizationRepository.class);
        var refunds = mock(RefundRepository.class);
        var service = new EscrowRefundRecoveryService(charges, attempts, members, approvals, quotes, names, stripe, originals, histories,
                refunds, mock(PlatformTransactionManager.class));
        UUID escrow = UUID.randomUUID(), attemptId = UUID.randomUUID(), account = UUID.randomUUID(), approval = UUID.randomUUID();
        var actor = new PaymentApprovalActor(7L, "new-session");
        long stripeAmount = bearer == FeeBearer.PAYER ? 100L : 105L;
        var a = EscrowRefundAttempt.builder().escrowId(escrow).actorUserId(7L).sessionHash("old-session")
                .bindingHash("binding").identityHash("identity").operation("REFUND").feeBearer(bearer)
                .requestedAmount(100L).currency("JPY").stripeRefundAmount(stripeAmount)
                .stripePaymentIntentId("pi_old").stripeChargeId("ch_old").stripeTransferId("tr_old")
                .stripeRefundedBefore(0L).refundSequence(1).settlementAmount(100L).residualBefore(975L)
                .status(EscrowRefundAttempt.Status.COMPLETED).resultStatus(EscrowStatus.PARTIALLY_REFUNDED)
                .refundedAmount(100L).residualAmount(875L).build();
        a.setId(attemptId);
        var q = new ConnectChargeService.RefundQuote(escrow, EscrowStatus.PARTIALLY_REFUNDED, "JPY", "pi_old", account,
                bearer, 875L, 875L, 875L, bearer == FeeBearer.PAYER, bearer == FeeBearer.PAYEE,
                bearer == FeeBearer.PAYEE, "REFUND", ScopeKind.USER, 3L, EscrowSourceKind.RECRUITMENT,
                1L, 2L, 1025L, 50L, ScopeKind.ORG, 4L, "acct_original", 2, null);
        var vault = new SecretTokenVault();
        var binding = new PaymentApprovalStore.Binding("7", "new-session", "ESCROW_REFUND_RECOVERY", "ESCROW:" + escrow,
                attemptId.toString(), stripeAmount, "JPY", vault.hash("binding:identity:re_old"), "ORIGINAL_PAYMENT_METHOD");
        String hash = vault.hash(binding.toString());
        var storedQuote = new java.util.concurrent.atomic.AtomicReference<String>();
        when(values.setIfAbsent(anyString(), anyString(), eq(java.time.Duration.ofMinutes(5)))).thenAnswer(call -> {
            storedQuote.set(call.getArgument(1));
            return true;
        });
        when(values.get(anyString())).thenAnswer(call -> storedQuote.get());
        quotes.save(approval, actor, escrow, "tr_old", hash);
        var history = EscrowRefundReauthorizationEntity.builder().escrowRefundAttemptId(attemptId).approvalId(approval)
                .actorUserId(7L).sessionHash(legacy ? "new-session" : null)
                .bindingHash(legacy ? hash : binding.contents()).stripeRefundId("re_old").build();
        when(histories.findByApprovalId(approval)).thenReturn(Optional.of(history));
        when(charges.previewRefundForUpdate(escrow, null, FeeBearer.PAYER, 7L)).thenReturn(q);
        when(attempts.findByIdForUpdate(attemptId)).thenReturn(Optional.of(a));
        var metadata = Map.of("mannschaftEscrowRefundAttempt", attemptId.toString(), "mannschaftEscrowId", escrow.toString(),
                "mannschaftRefundActor", "7", "mannschaftFeeBearer", bearer.name(), "mannschaftRefundSequence", "1");
        when(stripe.resolveTransferIdFromPaymentIntent("pi_old")).thenReturn("tr_old");
        when(stripe.retrieveTransferDestination("tr_old")).thenReturn("acct_original");
        when(stripe.retrieveRefundableCharge("pi_old")).thenReturn(new StripePaymentProvider.RefundableCharge("pi_old", "ch_old", 1025, stripeAmount, "jpy", "tr_old"));
        when(stripe.findEscrowRefund("pi_old", attemptId.toString())).thenReturn(Optional.of(
                new StripePaymentProvider.EscrowRefundDetails("re_old", "succeeded", "pi_old", "ch_old", stripeAmount,
                        "jpy", bearer == FeeBearer.PAYEE ? "trr_payee" : null, metadata)));
        if (bearer == FeeBearer.PAYER) when(stripe.findEscrowReversal("tr_old", attemptId.toString())).thenReturn(Optional.of(
                new StripePaymentProvider.EscrowReversalDetails("trr_old", "tr_old", 100, "jpy", metadata)));
        else when(stripe.retrieveEscrowReversal("tr_old", "trr_payee")).thenReturn(
                new StripePaymentProvider.EscrowReversalDetails("trr_payee", "tr_old", 100, "jpy", Map.of()));
        when(refunds.findByStripeRefundId("re_old")).thenReturn(Optional.of(RefundEntity.builder()
                .escrowTransactionId(escrow).stripeRefundId("re_old").amount(100L).currency("JPY")
                .escrowRefundAttemptId(legacy ? null : attemptId)
                .refundedByUserId(7L).status(RefundStatus.SUCCEEDED).build()));
        assertThatThrownBy(() -> service.recover(escrow, approval, new PaymentApprovalActor(7L, "other-session")))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(approvals);
        if (bearer == FeeBearer.PAYEE) {
            assertThatThrownBy(() -> service.recover(escrow, approval, actor)).isInstanceOf(BusinessException.class);
            verify(charges, never()).recoverApprovedRefund(any(), any(), any(), any(), any(), any(), any(), any(), any());
            verify(stripe, never()).createConnectRefund(anyString(), anyLong(), anyString(), anyBoolean(), anyBoolean(), anyString(), any());
            verify(stripe, never()).reverseTransfer(anyString(), anyLong(), anyString(), any());
            return;
        }
        var result = service.recover(escrow, approval, actor);
        assertThat(result.status()).isEqualTo(EscrowStatus.PARTIALLY_REFUNDED);
        assertThat(result.refundedAmount()).isEqualTo(100L);
        verify(approvals).requireConsumed(approval, binding);
        verify(charges, never()).recoverApprovedRefund(any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(stripe, never()).createConnectRefund(anyString(), anyLong(), anyString(), anyBoolean(), anyBoolean(), anyString(), any());
        verify(stripe, never()).reverseTransfer(anyString(), anyLong(), anyString(), any());
    }
}
