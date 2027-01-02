package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.EscrowRefundDetails;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.EscrowReversalDetails;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.RefundableCharge;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class EscrowRefundWithdrawalEvidenceServiceTest {
    private static final UUID ATTEMPT = UUID.fromString("019b3b49-8d63-7a2d-91ed-8f630b5bda19");
    private static final UUID ESCROW = UUID.fromString("019b3b49-8d63-7a2d-91ed-8f630b5bda1a");
    private static final Map<String, String> METADATA = Map.of(
            "mannschaftEscrowRefundAttempt", ATTEMPT.toString(), "mannschaftEscrowId", ESCROW.toString(),
            "mannschaftRefundActor", "7", "mannschaftFeeBearer", "PAYER", "mannschaftRefundSequence", "2");

    @Mock private StripePaymentProvider stripe;

    @Test
    void 同じ個別返金と明示巻戻しが成立していれば証拠を返す() {
        var reversal = new EscrowReversalDetails("trr_original", "tr_original", 3000, "JPY", METADATA);
        when(stripe.retrieveEscrowRefund("re_original")).thenReturn(refund("re_original", "succeeded", METADATA));
        when(stripe.retrieveRefundableCharge("pi_original")).thenReturn(charge("tr_original", 3400));
        when(stripe.findEscrowReversal("tr_original", ATTEMPT.toString())).thenReturn(Optional.of(reversal));

        var evidence = new EscrowRefundWithdrawalEvidenceService(stripe).findSucceeded(attempt(), "re_original");

        assertThat(evidence).hasValueSatisfying(value -> {
            assertThat(value.refund().refundId()).isEqualTo("re_original");
            assertThat(value.reversal().reversalId()).isEqualTo("trr_original");
        });
        verify(stripe).retrieveEscrowRefund("re_original");
        verify(stripe).retrieveRefundableCharge("pi_original");
        verify(stripe).findEscrowReversal("tr_original", ATTEMPT.toString());
        verifyNoMoreInteractions(stripe);
    }

    @ParameterizedTest
    @ValueSource(strings = {"pending", "requires_action", "failed", "canceled"})
    void 成立以外を成立証拠として返さない(String status) {
        when(stripe.retrieveEscrowRefund("re_original")).thenReturn(refund("re_original", status, METADATA));

        assertThat(new EscrowRefundWithdrawalEvidenceService(stripe).findSucceeded(attempt(), "re_original")).isEmpty();
        verify(stripe).retrieveEscrowRefund("re_original");
        verifyNoMoreInteractions(stripe);
    }

    @Test
    void 同じChargeでも返金IDや操作者が異なれば拒否する() {
        var service = new EscrowRefundWithdrawalEvidenceService(stripe);
        var wrongActor = new java.util.HashMap<>(METADATA);
        wrongActor.put("mannschaftRefundActor", "8");
        when(stripe.retrieveEscrowRefund("re_original"))
                .thenReturn(refund("re_different", "succeeded", METADATA))
                .thenReturn(refund("re_original", "succeeded", wrongActor));

        assertThat(service.findSucceeded(attempt(), "re_original")).isEmpty();
        assertThat(service.findSucceeded(attempt(), "re_original")).isEmpty();
        verify(stripe, org.mockito.Mockito.times(2)).retrieveEscrowRefund("re_original");
        verifyNoMoreInteractions(stripe);
    }

    @Test
    void Charge累計不足またはTransfer不一致では巻戻しを照合しない() {
        var service = new EscrowRefundWithdrawalEvidenceService(stripe);
        when(stripe.retrieveEscrowRefund("re_original")).thenReturn(refund("re_original", "succeeded", METADATA));
        when(stripe.retrieveRefundableCharge("pi_original"))
                .thenReturn(charge("tr_original", 3199)).thenReturn(charge("tr_other", 3400));

        assertThat(service.findSucceeded(attempt(), "re_original")).isEmpty();
        assertThat(service.findSucceeded(attempt(), "re_original")).isEmpty();
        verify(stripe, org.mockito.Mockito.times(2)).retrieveEscrowRefund("re_original");
        verify(stripe, org.mockito.Mockito.times(2)).retrieveRefundableCharge("pi_original");
        verifyNoMoreInteractions(stripe);
    }

    @Test
    void 巻戻し不在や精算額不一致は成立証拠として返さない() {
        var service = new EscrowRefundWithdrawalEvidenceService(stripe);
        when(stripe.retrieveEscrowRefund("re_original")).thenReturn(refund("re_original", "succeeded", METADATA));
        when(stripe.retrieveRefundableCharge("pi_original")).thenReturn(charge("tr_original", 3400));
        when(stripe.findEscrowReversal("tr_original", ATTEMPT.toString())).thenReturn(Optional.empty(), Optional.of(
                new EscrowReversalDetails("trr_original", "tr_original", 2999, "JPY", METADATA)));

        assertThat(service.findSucceeded(attempt(), "re_original")).isEmpty();
        assertThat(service.findSucceeded(attempt(), "re_original")).isEmpty();
    }

    @Test
    void 未送信の予約や既知IDがない試行やPAYEEは照会せず保留する() {
        var service = new EscrowRefundWithdrawalEvidenceService(stripe);

        assertThat(service.findSucceeded(attempt().toBuilder().status(EscrowRefundAttempt.Status.RESERVED)
                .dispatchStartedAt(null).build(), "re_original")).isEmpty();
        assertThat(service.findSucceeded(attempt(), null)).isEmpty();
        assertThat(service.findSucceeded(attempt().toBuilder().feeBearer(FeeBearer.PAYEE).build(), "re_original")).isEmpty();
        verifyNoInteractions(stripe);
    }

    @Test
    void Stripe照会をDBトランザクション外に限定する() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThatThrownBy(() -> new EscrowRefundWithdrawalEvidenceService(stripe).findSucceeded(attempt(), "re_original"))
                    .isInstanceOf(IllegalStateException.class);
            verifyNoInteractions(stripe);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test
    void 未記帳の返金には検索で見つかる同じ返金と保存済み巻戻しの成功が必要() {
        var dispatched = attempt().toBuilder().status(EscrowRefundAttempt.Status.RESERVED)
                .payerDispatchStage(EscrowRefundAttempt.PayerDispatchStage.REFUND_DISPATCHED)
                .stripeTransferReversalId("trr_original").build();
        var service = new EscrowRefundWithdrawalEvidenceService(stripe);
        var escrow = EscrowTransactionEntity.builder().id(ESCROW).stripePaymentIntentId("pi_original")
                .amount(5000L).currency("JPY").build();
        when(stripe.findEscrowRefund("pi_original", ATTEMPT.toString()))
                .thenReturn(Optional.empty(), Optional.of(refund("re_original", "succeeded", METADATA)));
        when(stripe.retrieveRefundableCharge("pi_original")).thenReturn(charge("tr_original", 3200));
        when(stripe.retrieveTransferDestination("tr_original")).thenReturn("acct_original");
        when(stripe.retrieveEscrowReversal("tr_original", "trr_original")).thenReturn(
                new EscrowReversalDetails("trr_original", "tr_original", 3000, "JPY", METADATA));

        assertThat(service.findUnrecordedSucceeded(dispatched, escrow, "acct_original")).isEmpty();
        assertThat(service.findUnrecordedSucceeded(dispatched, escrow, "acct_original"))
                .hasValueSatisfying(found -> assertThat(found.refund().refundId()).isEqualTo("re_original"));
        verify(stripe, org.mockito.Mockito.times(2)).findEscrowRefund("pi_original", ATTEMPT.toString());
        verify(stripe).retrieveRefundableCharge("pi_original");
        verify(stripe).retrieveTransferDestination("tr_original");
        verify(stripe).retrieveEscrowReversal("tr_original", "trr_original");
        verifyNoMoreInteractions(stripe);
    }

    @Test
    void 工程情報がない旧試行や返金の送信担当が未確定の試行を管理者は検索しない() {
        var archived = attempt().toBuilder().status(EscrowRefundAttempt.Status.RESERVED).build();
        var service = new EscrowRefundWithdrawalEvidenceService(stripe);
        var escrow = EscrowTransactionEntity.builder().id(ESCROW).stripePaymentIntentId("pi_original")
                .amount(5000L).currency("JPY").build();

        assertThat(service.findUnrecordedSucceeded(archived, escrow, "acct_original")).isEmpty();
        assertThat(service.findUnrecordedSucceeded(
                archived.toBuilder().payerDispatchStage(EscrowRefundAttempt.PayerDispatchStage.REVERSAL_VERIFIED)
                        .stripeTransferReversalId("trr_original").build(), escrow, "acct_original")).isEmpty();
        verifyNoInteractions(stripe);
    }

    private EscrowRefundAttempt attempt() {
        return EscrowRefundAttempt.builder().id(ATTEMPT).escrowId(ESCROW).actorUserId(7L)
                .operation("REFUND").status(EscrowRefundAttempt.Status.COMPLETED).feeBearer(FeeBearer.PAYER)
                .dispatchStartedAt(Instant.parse("2026-12-20T12:00:00Z")).stripePaymentIntentId("pi_original")
                .stripeChargeId("ch_original").stripeTransferId("tr_original").currency("JPY")
                .settlementAmount(3000L).stripeRefundAmount(3000L).stripeRefundedBefore(200L).refundSequence(2).build();
    }

    private RefundableCharge charge(String transfer, long refunded) {
        return new RefundableCharge("pi_original", "ch_original", 5000, refunded, "jpy", transfer);
    }

    private EscrowRefundDetails refund(String id, String status, Map<String, String> metadata) {
        return new EscrowRefundDetails(id, status, "pi_original", "ch_original", 3000, "jpy", null, metadata);
    }
}
