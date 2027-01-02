package com.mannschaft.app.payment.service;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.*;
import com.mannschaft.app.common.*;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.payment.*;
import com.mannschaft.app.payment.entity.*;
import com.mannschaft.app.payment.escrow.*;
import com.mannschaft.app.payment.repository.*;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 復旧は Stripe の既存返金のみを対象にし、元の実行者と metadata を再照合する。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class MemberRefundRecoveryTest {
    @Mock ScopeContentAccessGate access;
    @Mock PaymentItemService items;
    @Mock MemberPaymentRepository payments;
    @Mock MemberRefundAttemptRepository attempts;
    @Mock MemberRefundReauthorizationRepository reauthorizations;
    @Mock EscrowTransactionRepository escrows;
    @Mock EscrowRefundAttemptRepository escrowAttempts;
    @Mock StripePaymentProvider stripe;
    @Mock PaymentApprovalService approvals;
    @Mock MemberRefundQuoteStore quotes;
    @Mock NameResolverService names;
    @Mock MemberPaymentEntity payment;
    @Mock PaymentItemEntity item;
    @Mock MemberRefundAttemptEntity attempt;
    MemberRefundApprovalService service;
    UUID attemptId = UUID.randomUUID();
    UUID approvalId = UUID.randomUUID();
    PaymentApprovalActor actor = new PaymentApprovalActor(7L, "new-session");
    SecretTokenVault vault = new SecretTokenVault();

    @BeforeEach void setup() {
        service = new MemberRefundApprovalService(access, items, payments, attempts, reauthorizations, escrows,
                escrowAttempts, stripe, approvals, quotes, names);
        when(items.findByIdAndOrganizationIdOrThrow(20L, 10L)).thenReturn(item);
        when(item.getName()).thenReturn("会費");
        when(payments.findOneByIdAndPaymentItemId(30L, 20L)).thenReturn(Optional.of(payment));
        when(payment.getId()).thenReturn(30L);
        when(payment.getUserId()).thenReturn(8L);
        when(payment.getPayerUserId()).thenReturn(null);
        when(payment.getPaymentMethod()).thenReturn(PaymentMethod.STRIPE);
        when(payment.getStatus()).thenReturn(PaymentStatus.PAID);
        when(payment.getCurrency()).thenReturn("JPY");
        when(payment.getStripePaymentIntentId()).thenReturn("pi_original");
        when(attempts.findByMemberPaymentIdAndStatusNot(30L, MemberRefundAttemptEntity.Status.FAILED))
                .thenReturn(List.of(attempt));
        when(attempt.getId()).thenReturn(attemptId);
        when(attempt.getActorUserId()).thenReturn(7L);
        when(attempt.getSessionHash()).thenReturn("old-session");
        when(attempt.getMemberPaymentId()).thenReturn(30L);
        when(attempt.getPaymentItemId()).thenReturn(20L);
        when(attempt.getStripePaymentIntentId()).thenReturn("pi_original");
        when(attempt.getStripeChargeId()).thenReturn("ch_original");
        when(attempt.getCurrency()).thenReturn("jpy");
        when(attempt.getCapturedMinor()).thenReturn(3000L);
        when(attempt.getRefundedMinor()).thenReturn(0L);
        when(attempt.getAmountMinor()).thenReturn(3000L);
        when(attempt.getStatus()).thenReturn(MemberRefundAttemptEntity.Status.SENDING);
        String contents = String.join(":", "30", "8", "none", vault.hash("会費"), "pi_original", "ch_original",
                "3000", "0", "none", "REVERSE_TRANSFER_UNSET", "REFUND_APPLICATION_FEE_UNSET");
        var binding = new PaymentApprovalStore.Binding("7", "old-session", "MEMBER_PAYMENT_REFUND", "ORGANIZATION:10",
                "30", 3000, "jpy", contents, "ORIGINAL_PAYMENT_METHOD");
        when(attempt.getBindingHash()).thenReturn(vault.hash(binding.toString()));
        when(stripe.retrieveRefundableCharge("pi_original")).thenReturn(new StripePaymentProvider.RefundableCharge(
                "pi_original", "ch_original", 3000, 3000, "jpy", null));
        when(stripe.findExplicitRefund("pi_original", "member-refund-" + attemptId)).thenReturn(Optional.of(refund("7", "3000")));
        when(approvals.prepare(any())).thenReturn(approvalId);
    }
    StripePaymentProvider.ExplicitRefundDetails refund(String refundedBy, String amount) {
        return new StripePaymentProvider.ExplicitRefundDetails("re_original", "succeeded", "pi_original", "ch_original",
                Long.parseLong(amount), "jpy", "member-refund-" + attemptId, "30", refundedBy);
    }
    @ParameterizedTest
    @EnumSource(value = PaymentMethod.class, names = {"CASH", "BANK_TRANSFER", "MANUAL"})
    void オフライン支払いの返金見積は拒否する(PaymentMethod method) {
        when(payment.getPaymentMethod()).thenReturn(method);
        assertThatThrownBy(() -> service.prepare(MemberRefundApprovalService.Scope.ORGANIZATION, 10L, 20L, 30L, actor))
                .isInstanceOfSatisfying(BusinessException.class, error ->
                        assertThat(error.getErrorCode()).isEqualTo(PaymentErrorCode.MANUAL_PAYMENT_NOT_REFUNDABLE));
        verifyNoInteractions(stripe, approvals);
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = {"PENDING", "REFUNDED", "CANCELLED"})
    void 支払済み以外の返金見積は拒否する(PaymentStatus status) {
        when(payment.getStatus()).thenReturn(status);
        assertThatThrownBy(() -> service.prepare(MemberRefundApprovalService.Scope.ORGANIZATION, 10L, 20L, 30L, actor))
                .isInstanceOfSatisfying(BusinessException.class, error ->
                        assertThat(error.getErrorCode()).isEqualTo(PaymentApprovalErrorCode.REQUIRED));
        verifyNoInteractions(stripe, approvals);
    }

    @Test void 別セッションの同じ元実行者が同じStripe返金の再認証を準備できる() {
        var result = service.prepareRecovery(MemberRefundApprovalService.Scope.ORGANIZATION, 10L, 20L, 30L, null, actor);
        assertThat(result.transactionId()).isEqualTo(approvalId);
        verify(quotes).saveRecovery(eq(approvalId), eq(actor), eq(30L), any(), anyString(), eq(attemptId), any());
        verify(payments, never()).findForRefundUpdate(30L, 20L);
        verify(attempts, never()).findCurrentForUpdate(30L, MemberRefundAttemptEntity.Status.FAILED);
        verify(stripe, never()).createExplicitRefund(anyString(), anyLong(), anyLong(), anyLong(), anyString());
    }
    @Test void 再認証の完了は元試行に追記し新しい返金を作成しない() {
        service.prepareRecovery(MemberRefundApprovalService.Scope.ORGANIZATION, 10L, 20L, 30L, attemptId, actor);
        ArgumentCaptor<PaymentApprovalStore.ApprovalBinding> captured = ArgumentCaptor.forClass(PaymentApprovalStore.ApprovalBinding.class);
        verify(approvals).prepare(captured.capture());
        var binding = captured.getValue();
        var charge = new StripePaymentProvider.RefundableCharge("pi_original", "ch_original", 3000, 0, "jpy", null);
        when(quotes.require(approvalId, actor, 30L)).thenReturn(new MemberRefundQuoteStore.Draft(
                7L, "new-session", 30L, charge, vault.hash(binding.toString()), attemptId, (PaymentApprovalStore.Binding) binding));
        stubPaymentLock();
        when(attempts.findForUpdate(attemptId)).thenReturn(Optional.of(attempt));
        when(attempts.findCurrentForUpdate(30L, MemberRefundAttemptEntity.Status.FAILED)).thenReturn(List.of(attempt));
        when(reauthorizations.findByApprovalId(approvalId)).thenReturn(Optional.empty());
        var result = service.recover(MemberRefundApprovalService.Scope.ORGANIZATION, 10L, 20L, 30L, approvalId, actor);
        assertThat(result.attemptId()).isEqualTo(attemptId);
        verify(approvals).consume(eq(approvalId), eq(binding));
        verify(reauthorizations).saveAndFlush(any(MemberRefundReauthorizationEntity.class));
        verify(attempt).recordSubmitted("re_original");
        verify(stripe, never()).createExplicitRefund(anyString(), anyLong(), anyLong(), anyLong(), anyString());
    }
    @Test void 別の実行者はStripe情報の照会前に拒否する() {
        assertThatThrownBy(() -> service.prepareRecovery(MemberRefundApprovalService.Scope.ORGANIZATION, 10L, 20L, 30L,
                attemptId, new PaymentApprovalActor(9L, "other"))).isInstanceOf(BusinessException.class);
        verifyNoInteractions(stripe);
    }
    @Test void Stripeの元実行者metadataが異なれば拒否する() {
        when(stripe.findExplicitRefund("pi_original", "member-refund-" + attemptId)).thenReturn(Optional.of(refund("9", "3000")));
        assertThatThrownBy(() -> service.prepareRecovery(MemberRefundApprovalService.Scope.ORGANIZATION, 10L, 20L, 30L,
                attemptId, actor)).isInstanceOf(BusinessException.class);
        verify(approvals, never()).prepare(any());
        verify(stripe, never()).createExplicitRefund(anyString(), anyLong(), anyLong(), anyLong(), anyString());
    }
    @Test void 試行キーに一致する返金が見つからなければ新規返金を起こさない() {
        when(stripe.findExplicitRefund("pi_original", "member-refund-" + attemptId)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.prepareRecovery(MemberRefundApprovalService.Scope.ORGANIZATION, 10L, 20L, 30L,
                attemptId, actor)).isInstanceOf(BusinessException.class);
        verify(stripe, never()).createExplicitRefund(anyString(), anyLong(), anyLong(), anyLong(), anyString());
    }
    @Test void 終端の再承認はValkey照合だけで応答しStripeを呼ばない() {
        service.prepareRecovery(MemberRefundApprovalService.Scope.ORGANIZATION, 10L, 20L, 30L, attemptId, actor);
        ArgumentCaptor<PaymentApprovalStore.ApprovalBinding> captured =
                ArgumentCaptor.forClass(PaymentApprovalStore.ApprovalBinding.class);
        verify(approvals).prepare(captured.capture());
        var binding = (PaymentApprovalStore.Binding) captured.getValue();
        var charge = new StripePaymentProvider.RefundableCharge("pi_original", "ch_original", 3000, 0, "jpy", null);
        when(quotes.require(approvalId, actor, 30L)).thenReturn(new MemberRefundQuoteStore.Draft(
                7L, "new-session", 30L, charge, vault.hash(binding.toString()), attemptId, binding));
        stubPaymentLock();
        when(attempts.findForUpdate(attemptId)).thenReturn(Optional.of(attempt));
        var recorded = MemberRefundReauthorizationEntity.builder().memberRefundAttemptId(attemptId)
                .approvalId(approvalId).build();
        when(reauthorizations.findByApprovalId(approvalId)).thenReturn(Optional.of(recorded));
        when(attempt.getStatus()).thenReturn(MemberRefundAttemptEntity.Status.SUCCEEDED);
        when(payment.getStatus()).thenReturn(PaymentStatus.REFUNDED);
        when(payment.getStripeRefundId()).thenReturn("re_original");
        when(attempt.getStripeRefundId()).thenReturn("re_original");
        org.mockito.Mockito.clearInvocations(stripe);

        var replay = service.recover(MemberRefundApprovalService.Scope.ORGANIZATION, 10L, 20L, 30L, approvalId, actor);

        assertThat(replay.status()).isEqualTo(MemberRefundAttemptEntity.Status.SUCCEEDED);
        verify(approvals).requireConsumed(approvalId, binding);
        verify(approvals, never()).consume(any(), any());
        verifyNoInteractions(stripe);
    }

    private void stubPaymentLock() {
        var route = mock(MemberPaymentRepository.RefundLockTarget.class);
        when(route.getPaymentIntentId()).thenReturn("pi_original");
        when(payments.findRefundLockTarget(30L, 20L)).thenReturn(Optional.of(route));
        when(payments.findForRefundUpdate(30L, 20L)).thenReturn(Optional.of(payment));
    }

    @Test void 確定の成否で本人情報を消し未確定は保持する() {
        var pending = MemberRefundAttemptEntity.builder().status(MemberRefundAttemptEntity.Status.SUBMITTED)
                .actorUserId(7L).sessionHash("session").bindingHash("binding").build();
        var success = pending.toBuilder().build();
        var failure = pending.toBuilder().build();
        assertThatThrownBy(pending::eraseConfirmedIdentity).isInstanceOf(IllegalStateException.class);
        assertThat(pending.getSessionHash()).isEqualTo("session");

        success.markSucceeded();
        failure.markFailed();

        assertThat(success.getActorUserId()).isEqualTo(7L);
        assertThat(success.getSessionHash()).isNull();
        assertThat(success.getBindingHash()).isNull();
        assertThat(failure.getActorUserId()).isNull();
        assertThat(failure.getSessionHash()).isNull();
        assertThat(failure.getBindingHash()).isNull();
    }
}
