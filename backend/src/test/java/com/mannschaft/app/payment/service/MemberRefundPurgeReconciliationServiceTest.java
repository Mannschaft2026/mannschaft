package com.mannschaft.app.payment.service;

import com.mannschaft.app.payment.PaymentMethod;
import com.mannschaft.app.payment.PaymentStatus;
import com.mannschaft.app.payment.entity.MemberPaymentEntity;
import com.mannschaft.app.payment.entity.MemberRefundAttemptEntity;
import com.mannschaft.app.payment.entity.MemberRefundAttemptEntity.Status;
import com.mannschaft.app.payment.repository.MemberRefundAttemptRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.ExplicitRefundDetails;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.RefundableCharge;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class MemberRefundPurgeReconciliationServiceTest {
    private static final long USER = 11L;
    private static final long PAYMENT = 12L;
    private static final long ITEM = 13L;
    private static final UUID ATTEMPT = UUID.randomUUID();
    private static final String KEY = "member-refund-" + ATTEMPT;
    private static final List<Status> PENDING = List.of(Status.SENDING, Status.SUBMITTED);

    @Mock private MemberRefundAttemptRepository attempts;
    @Mock private MemberRefundApprovalService approvals;
    @Mock private StripePaymentProvider stripe;
    @Mock private PlatformTransactionManager transactionManager;
    private MemberRefundPurgeReconciliationService service;

    @BeforeEach
    void setUp() {
        service = new MemberRefundPurgeReconciliationService(attempts, approvals, stripe, transactionManager);
    }

    @Test
    void confirmedSendingBindsTheRefundIdWithoutChangingTheExistingRefundDate() {
        var sending = attempt(Status.SENDING, null);
        var refundDate = LocalDateTime.of(2026, 12, 15, 10, 0);
        var payment = payment(PaymentStatus.REFUNDED).toBuilder().refundedAt(refundDate).build();
        pending(sending);
        when(stripe.findExplicitRefund("pi", KEY)).thenReturn(Optional.of(refund("succeeded")));
        when(stripe.retrieveRefundableCharge("pi")).thenReturn(new RefundableCharge("pi", "ch", 500, 500, "JPY", null));
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(approvals.lockPaymentAndEscrow(PAYMENT, ITEM)).thenReturn(payment);
        when(attempts.findForUpdate(ATTEMPT)).thenReturn(Optional.of(sending));

        service.reconcileForWithdrawal(USER);

        var order = inOrder(stripe, transactionManager, approvals, attempts);
        order.verify(stripe).findExplicitRefund("pi", KEY);
        order.verify(stripe).retrieveRefundableCharge("pi");
        order.verify(transactionManager).getTransaction(any());
        order.verify(approvals).lockPaymentAndEscrow(PAYMENT, ITEM);
        order.verify(attempts).findForUpdate(ATTEMPT);
        order.verify(approvals).finishTerminal(sending, true);
        assertThat(payment.getStripeRefundId()).isEqualTo("re");
        assertThat(payment.getRefundedAt()).isEqualTo(refundDate);
    }

    @Test
    void aMissingRefundLeavesItsAttemptUntouchedAndDoesNotStartATransaction() {
        pending(attempt(Status.SENDING, null));
        when(stripe.findExplicitRefund("pi", KEY)).thenReturn(Optional.empty());

        service.reconcileForWithdrawal(USER);

        verifyNoInteractions(transactionManager, approvals);
    }

    @Test
    void terminalFailureUsesOnlyTheStoredRefundAndDoesNotMarkPaymentRefunded() {
        var submitted = attempt(Status.SUBMITTED, "re");
        var payment = payment(PaymentStatus.PAID);
        pending(submitted);
        when(stripe.retrieveExplicitRefund("re")).thenReturn(refund("canceled"));
        when(stripe.retrieveRefundableCharge("pi")).thenReturn(new RefundableCharge("pi", "ch", 500, 0, "JPY", null));
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(approvals.lockPaymentAndEscrow(PAYMENT, ITEM)).thenReturn(payment);
        when(attempts.findForUpdate(ATTEMPT)).thenReturn(Optional.of(submitted));

        service.reconcileForWithdrawal(USER);

        var order = inOrder(stripe, transactionManager, approvals);
        order.verify(stripe).retrieveExplicitRefund("re");
        order.verify(stripe).retrieveRefundableCharge("pi");
        order.verify(transactionManager).getTransaction(any());
        order.verify(approvals).lockPaymentAndEscrow(PAYMENT, ITEM);
        order.verify(approvals).finishTerminal(submitted, false);
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.PAID);
    }

    @Test
    void aPendingRefundDoesNotChangeTheAttempt() {
        pending(attempt(Status.SUBMITTED, "re"));
        when(stripe.retrieveExplicitRefund("re")).thenReturn(refund("pending"));

        service.reconcileForWithdrawal(USER);

        verifyNoInteractions(transactionManager, approvals);
    }

    @Test
    void aDifferentLockedGenerationCannotApplyTheObservedRefund() {
        pending(attempt(Status.SENDING, null));
        var payment = payment(PaymentStatus.PAID);
        when(stripe.findExplicitRefund("pi", KEY)).thenReturn(Optional.of(refund("succeeded")));
        when(stripe.retrieveRefundableCharge("pi")).thenReturn(new RefundableCharge("pi", "ch", 500, 500, "JPY", null));
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(approvals.lockPaymentAndEscrow(PAYMENT, ITEM)).thenReturn(payment);
        when(attempts.findForUpdate(ATTEMPT)).thenReturn(Optional.of(attempt(Status.SUBMITTED, "other-refund")));

        service.reconcileForWithdrawal(USER);

        org.mockito.Mockito.verify(approvals, org.mockito.Mockito.never()).finishTerminal(any(),
                org.mockito.ArgumentMatchers.anyBoolean());
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.PAID);
    }

    private void pending(MemberRefundAttemptEntity attempt) {
        when(attempts.findByActorUserIdAndStatusInOrderByUpdatedAtAscIdAsc(USER, PENDING,
                PageRequest.of(0, MemberRefundPurgeReconciliationService.MAX_ATTEMPTS_PER_RETRY))).thenReturn(List.of(attempt));
    }

    private MemberRefundAttemptEntity attempt(Status status, String refundId) {
        return MemberRefundAttemptEntity.builder().id(ATTEMPT).actorUserId(USER).memberPaymentId(PAYMENT)
                .paymentItemId(ITEM).status(status).updatedAt(Instant.EPOCH).stripePaymentIntentId("pi")
                .stripeChargeId("ch").amountMinor(500L).capturedMinor(500L).refundedMinor(0L).currency("jpy")
                .stripeRefundId(refundId).build();
    }

    private MemberPaymentEntity payment(PaymentStatus status) {
        return MemberPaymentEntity.builder().id(PAYMENT).status(status).stripePaymentIntentId("pi")
                .paymentMethod(PaymentMethod.STRIPE).currency("jpy").build();
    }

    private ExplicitRefundDetails refund(String status) {
        return new ExplicitRefundDetails("re", status, "pi", "ch", 500, "jpy", KEY, "12", "11");
    }
}
