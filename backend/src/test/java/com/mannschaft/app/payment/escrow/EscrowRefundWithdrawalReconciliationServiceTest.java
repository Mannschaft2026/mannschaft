package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.payment.escrow.EscrowRefundWithdrawalEvidenceService.Succeeded;
import com.mannschaft.app.payment.connect.ConnectAccountEntity;
import com.mannschaft.app.payment.connect.ConnectAccountRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.EscrowReversalDetails;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.EscrowRefundDetails;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class EscrowRefundWithdrawalReconciliationServiceTest {
    private static final long USER = 21L;
    private static final UUID ESCROW = UUID.randomUUID();
    private static final UUID ATTEMPT = UUID.randomUUID();
    private static final UUID REFUND = UUID.randomUUID();
    private static final Instant DISPATCH = Instant.parse("2026-12-20T09:00:00Z");
    private final EscrowRefundAttemptRepository attempts = mock(EscrowRefundAttemptRepository.class);
    private final EscrowTransactionRepository escrows = mock(EscrowTransactionRepository.class);
    private final RefundRepository refunds = mock(RefundRepository.class);
    private final EscrowRefundWithdrawalEvidenceService evidence = mock(EscrowRefundWithdrawalEvidenceService.class);
    private final EscrowWebhookService projection = mock(EscrowWebhookService.class);
    private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
    private final ConnectAccountRepository accounts = mock(ConnectAccountRepository.class);
    private final LedgerEntryRepository ledger = mock(LedgerEntryRepository.class);
    private final EscrowRefundReauthorizationRepository histories = mock(EscrowRefundReauthorizationRepository.class);
    private final EscrowRefundAccounting accounting = new EscrowRefundAccounting(escrows, refunds, ledger);
    private final EscrowRefundWithdrawalReconciliationService service =
            new EscrowRefundWithdrawalReconciliationService(attempts, escrows, refunds, evidence, projection, manager,
                    accounts, accounting, histories);

    @Test
    void 同じ返金の成功だけをStripe読取後に既存ロック順で反映する() {
        var attempt = attempt();
        var refund = refund();
        var escrow = observeSuccess(attempt, refund);
        when(refunds.findByIdForUpdate(REFUND)).thenReturn(Optional.of(refund.toBuilder().build()));

        service.reconcileForWithdrawal(USER);

        var order = inOrder(evidence, manager, escrows, attempts, refunds, projection);
        order.verify(evidence).findSucceeded(attempt, "re_same");
        order.verify(manager).getTransaction(any());
        order.verify(escrows).findByIdForUpdate(ESCROW);
        order.verify(attempts).findByIdForUpdate(ATTEMPT);
        order.verify(refunds).findByIdForUpdate(REFUND);
        order.verify(projection).recordRefundSucceeded(escrow, refund);
    }

    @Test
    void 登録済み返金が無い試行を未送信や失敗に変えない() {
        candidate(attempt());
        when(refunds.findByEscrowRefundAttemptId(ATTEMPT)).thenReturn(Optional.empty());

        service.reconcileForWithdrawal(USER);

        verifyNoInteractions(evidence, manager, escrows, projection);
    }

    @Test
    void Stripeに成立証拠が無ければ書込トランザクションを開かない() {
        var attempt = attempt();
        candidate(attempt);
        when(refunds.findByEscrowRefundAttemptId(ATTEMPT)).thenReturn(Optional.of(refund()));
        when(evidence.findSucceeded(attempt, "re_same")).thenReturn(Optional.empty());

        service.reconcileForWithdrawal(USER);

        verifyNoInteractions(manager, escrows, projection);
    }

    @Test
    void Stripe照合後に別返金に差し替わった行を確定しない() {
        var attempt = attempt();
        var refund = refund();
        observeSuccess(attempt, refund);
        when(refunds.findByIdForUpdate(REFUND)).thenReturn(
                Optional.of(refund.toBuilder().stripeRefundId("re_other").build()));

        service.reconcileForWithdrawal(USER);

        verifyNoInteractions(projection);
    }

    @Test
    void Stripe照合後に既存Webhookが確定した行へ二重反映しない() {
        var attempt = attempt();
        var refund = refund();
        observeSuccess(attempt, refund);
        when(refunds.findByIdForUpdate(REFUND)).thenReturn(
                Optional.of(refund.toBuilder().status(RefundStatus.SUCCEEDED).build()));

        service.reconcileForWithdrawal(USER);

        verifyNoInteractions(projection);
    }

    @Test
    void Stripeで成立済みの未記帳結果を取引と同じ試行へ一度だけ記帳する() {
        var attempt = attempt().toBuilder().status(EscrowRefundAttempt.Status.RESERVED)
                .payerDispatchStage(EscrowRefundAttempt.PayerDispatchStage.REFUND_DISPATCHED)
                .stripeTransferReversalId("trr_same").settlementAmount(1000L).residualBefore(4000L).refundSequence(1).build();
        var accountId = UUID.randomUUID();
        var escrow = EscrowTransactionEntity.builder().id(ESCROW).stripePaymentIntentId("pi_same").currency("JPY")
                .payeeConnectAccountId(accountId).status(EscrowStatus.CAPTURED).amount(4200L).applicationFeeAmount(200L).build();
        var account = ConnectAccountEntity.builder().id(accountId).stripeAccountId("acct_same").build();
        var pendingHistory = EscrowRefundReauthorizationEntity.builder().escrowRefundAttemptId(ATTEMPT)
                .actorUserId(USER).build();
        var metadata = Map.<String, String>of();
        var external = new Succeeded(new EscrowRefundDetails("re_same", "succeeded", "pi_same", "ch_same",
                1000L, "JPY", null, metadata), new EscrowReversalDetails("trr_same", "tr_same", 1000L, "JPY", metadata));
        when(attempts.findUnrecordedWithdrawalRefunds(USER, EscrowRefundAttempt.Status.RESERVED, FeeBearer.PAYER,
                EscrowRefundAttempt.PayerDispatchStage.REFUND_DISPATCHED, PageRequest.of(0, 25))).thenReturn(List.of(attempt));
        when(escrows.findById(ESCROW)).thenReturn(Optional.of(escrow));
        when(accounts.findById(accountId)).thenReturn(Optional.of(account));
        when(escrows.findByIdForUpdate(ESCROW)).thenReturn(Optional.of(escrow));
        when(attempts.findByIdForUpdate(ATTEMPT)).thenReturn(Optional.of(attempt));
        when(evidence.findUnrecordedSucceeded(attempt, escrow, "acct_same")).thenReturn(Optional.of(external));
        when(histories.findByEscrowRefundAttemptIdAndActorUserIdAndStripeRefundIdIsNull(ATTEMPT, USER))
                .thenReturn(Optional.of(pendingHistory));
        when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

        service.reconcileForWithdrawal(USER);
        service.reconcileForWithdrawal(USER);

        var saved = org.mockito.ArgumentCaptor.forClass(RefundEntity.class);
        verify(refunds).save(saved.capture());
        assertThat(saved.getValue()).extracting(RefundEntity::getStripeRefundId, RefundEntity::getEscrowRefundAttemptId,
                RefundEntity::getStatus, RefundEntity::getAmount).containsExactly("re_same", ATTEMPT, RefundStatus.SUCCEEDED, 1000L);
        verify(ledger).saveAll(any());
        assertThat(attempt.getStatus()).isEqualTo(EscrowRefundAttempt.Status.COMPLETED);
        assertThat(escrow.getStatus()).isEqualTo(EscrowStatus.PARTIALLY_REFUNDED);
        assertThat(pendingHistory.getStripeRefundId()).isEqualTo("re_same");
        var order = inOrder(evidence, manager, escrows, attempts, refunds);
        order.verify(evidence).findUnrecordedSucceeded(attempt, escrow, "acct_same");
        order.verify(manager).getTransaction(any());
        order.verify(escrows).findByIdForUpdate(ESCROW);
        order.verify(attempts).findByIdForUpdate(ATTEMPT);
        order.verify(refunds).save(any());
        verifyNoInteractions(projection);
    }

    private void candidate(EscrowRefundAttempt attempt) {
        when(attempts.findPendingWithdrawalRefunds(USER, EscrowRefundAttempt.Status.COMPLETED,
                FeeBearer.PAYER, RefundStatus.PENDING, PageRequest.of(0, 25))).thenReturn(List.of(attempt));
    }

    private EscrowTransactionEntity observeSuccess(EscrowRefundAttempt attempt, RefundEntity refund) {
        candidate(attempt);
        when(refunds.findByEscrowRefundAttemptId(ATTEMPT)).thenReturn(Optional.of(refund));
        var details = mock(EscrowRefundDetails.class);
        when(details.refundId()).thenReturn("re_same");
        when(evidence.findSucceeded(attempt, "re_same")).thenReturn(Optional.of(new Succeeded(details, null)));
        var escrow = EscrowTransactionEntity.builder().id(ESCROW).stripePaymentIntentId("pi_same").currency("JPY").build();
        when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(escrows.findByIdForUpdate(ESCROW)).thenReturn(Optional.of(escrow));
        when(attempts.findByIdForUpdate(ATTEMPT)).thenReturn(Optional.of(attempt.toBuilder().build()));
        return escrow;
    }

    private EscrowRefundAttempt attempt() {
        return EscrowRefundAttempt.builder().id(ATTEMPT).escrowId(ESCROW).actorUserId(USER).status(EscrowRefundAttempt.Status.COMPLETED)
                .operation("REFUND").feeBearer(FeeBearer.PAYER).currency("JPY").stripePaymentIntentId("pi_same")
                .dispatchStartedAt(DISPATCH).updatedAt(DISPATCH).settlementAmount(1000L).build();
    }

    private RefundEntity refund() {
        return RefundEntity.builder().id(REFUND).escrowRefundAttemptId(ATTEMPT).escrowTransactionId(ESCROW)
                .refundedByUserId(USER).stripeRefundId("re_same").amount(1000L).currency("JPY")
                .status(RefundStatus.PENDING).build();
    }
}
