package com.mannschaft.app.payment.service;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.FeePolicy;
import com.mannschaft.app.payment.MembershipBillingErrorCode;
import com.mannschaft.app.payment.PaymentErrorCode;
import com.mannschaft.app.payment.dto.BulkCheckoutRequest;
import com.mannschaft.app.payment.dto.BulkCheckoutResultItem;
import com.mannschaft.app.payment.dto.ConnectCheckoutResponse;
import com.mannschaft.app.payment.escrow.ApprovedChargeSnapshot;
import com.mannschaft.app.payment.escrow.ConnectChargeService;
import java.util.List;
import java.time.Instant;
import java.util.function.Consumer;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class MemberPaymentLegacyBatchCheckoutTest {

    private final MemberPaymentBatchApprovalService carts = mock(MemberPaymentBatchApprovalService.class);
    private final MemberPaymentBatchAttemptService batches = mock(MemberPaymentBatchAttemptService.class);
    private final MemberPaymentApprovalService singles = mock(MemberPaymentApprovalService.class);
    private final PaymentApprovalService approvals = mock(PaymentApprovalService.class);
    private final ConnectChargeService charges = mock(ConnectChargeService.class);
    private final MemberPaymentApprovalAttemptService attempts = mock(MemberPaymentApprovalAttemptService.class);
    private final PaymentItemAccessFacade access = mock(PaymentItemAccessFacade.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final MemberPaymentBatchCheckoutService service = new MemberPaymentBatchCheckoutService(carts, batches,
            attempts, singles, access, approvals, charges, redis);
    private final PaymentApprovalActor actor = new PaymentApprovalActor(1L, "session");
    private final UUID approvalId = UUID.randomUUID();
    private final PaymentApprovalStore.Binding approved = new PaymentApprovalStore.Binding("1", "session",
            "MEMBERSHIP_BATCH_CHECKOUT", "MULTI_SCOPE", "CART", 1025L, "JPY", "approved-lines", "STRIPE_ELEMENT_ONE_TIME");

    @Test
    void 既に承認した明細と秘匿理由を元の順に返す() {
        when(singles.quoteBatchLine(11L, 1L, actor, null))
                .thenThrow(new BusinessException(PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND));
        var valid = new MemberPaymentBatchApprovalService.Selection(1L, 10L);
        useSettledAttempt(valid);

        var response = service.checkoutLegacy(new BulkCheckoutRequest(1L, List.of(11L, 10L), approvalId), actor);

        assertThat(response.results()).containsExactly(
                BulkCheckoutResultItem.skipped(11L, "ITEM_NOT_FOUND"),
                BulkCheckoutResultItem.checkedOut(10L));
        verifyNoInteractions(approvals, charges);
    }

    @Test
    void 購入可能になった明細は古い承認へ加えない() {
        var valid = new MemberPaymentBatchApprovalService.Selection(1L, 10L);
        useSettledAttempt(valid);

        assertThatThrownBy(() -> service.checkoutLegacy(new BulkCheckoutRequest(1L, List.of(10L, 11L), approvalId), actor))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(PaymentApprovalErrorCode.REQUIRED));
        verifyNoInteractions(approvals, charges);
    }

    @Test
    void 全明細が権原なしなら起票せず秘匿した結果だけを返す() {
        for (Long item : List.of(10L, 11L)) {
            when(singles.quoteBatchLine(item, 2L, actor, null))
                    .thenThrow(new BusinessException(MembershipBillingErrorCode.MEMBERSHIP_PAYER_NOT_AUTHORIZED));
        }

        var response = service.checkoutLegacy(new BulkCheckoutRequest(2L, List.of(11L, 10L)), actor);

        assertThat(response.results()).containsExactly(
                BulkCheckoutResultItem.skipped(11L, "NOT_AUTHORIZED"),
                BulkCheckoutResultItem.skipped(10L, "NOT_AUTHORIZED"));
        verifyNoInteractions(carts, batches, approvals, charges);
    }

    @Test
    void 保存済みカートの明細を差し替えたり重複させたりできない() {
        var lineA = savedLine(10L, approvedLine(10L), null);
        var lineB = savedLine(11L, approvedLine(11L), null);
        useBatch(List.of(lineA, lineB));

        for (var invalid : List.of(request(10L, 12L), request(10L, 10L), request(10L))) {
            assertThatThrownBy(() -> service.open(invalid, actor)).isInstanceOfSatisfying(BusinessException.class,
                    failure -> assertThat(failure.getErrorCode()).isEqualTo(PaymentApprovalErrorCode.REQUIRED));
        }
        assertThat(service.open(request(11L, 10L), actor).lines()).hasSize(2);
        verifyNoInteractions(carts, singles, attempts, access, approvals, charges);
    }

    @Test
    void 対象外になった明細だけを拒否し未変更の後続明細を起票できる() {
        var lineA = savedLine(10L, approvedLine(10L), null);
        var lineB = savedLine(11L, approvedLine(11L), null);
        useBatch(List.of(lineA, lineB));
        var request = request(10L, 11L);
        when(singles.quoteBatchLine(10L, 1L, actor, null))
                .thenThrow(new BusinessException(PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND));

        assertThat(service.open(request, actor).lines()).hasSize(2);
        assertThatThrownBy(() -> service.checkoutLine(request, lineA.lineId(), actor))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND));
        verifyNoInteractions(access, charges);

        when(singles.quoteBatchLine(11L, 1L, actor, null)).thenReturn(lineB.original());
        when(redis.execute(org.mockito.ArgumentMatchers.<RedisCallback<String>>any())).thenReturn("PONG");
        var reserved = new MemberPaymentApprovalAttemptService.Attempt(lineB.lineId(), 1L, 1L, 11L,
                actor.sessionHash(), "key-hash", approved, lineB.original().snapshot(), null, "RESERVED", null);
        var sending = new MemberPaymentApprovalAttemptService.Attempt(lineB.lineId(), 1L, 1L, 11L,
                actor.sessionHash(), "key-hash", approved, lineB.original().snapshot(), null, "SENDING", Instant.now());
        when(attempts.startSending(eq(lineB.lineId()), any())).thenAnswer(invocation -> {
            Consumer<MemberPaymentApprovalAttemptService.Attempt> validate = invocation.getArgument(1);
            validate.accept(reserved);
            return sending;
        });
        var result = new ConnectCheckoutResponse("client-secret-fixture", 123L, UUID.randomUUID());
        when(access.createApprovedConnectCheckout(11L, 1L, 1L, "approval-" + lineB.lineId(),
                lineB.original().snapshot())).thenReturn(result);

        assertThat(service.checkoutLine(request, lineB.lineId(), actor)).isSameAs(result);
        verify(batches).recordPayment(approvalId, lineB.lineId(), 123L, actor);
        verifyNoInteractions(carts, approvals);
    }

    @Test
    void 対象明細の回収配分が変われば後続を起票しない() {
        var target = savedLine(11L, approvedLine(11L), null);
        useBatch(List.of(savedLine(10L, approvedLine(10L), null), target));
        var baseline = target.original().snapshot();
        var changed = new ApprovedChargeSnapshot(baseline.chargeAmount(), baseline.currency(),
                baseline.payeeConnectAccountId(), baseline.stripeAccountId(), baseline.paymentMethodId(),
                baseline.confirmImmediately(), baseline.applicationFeeAmount(), baseline.feePolicy(), 1L);
        when(singles.quoteBatchLine(11L, 1L, actor, null)).thenReturn(new MemberPaymentApprovalService.BatchLine(
                target.original().prepared(), target.original().binding(), changed, target.original().donation()));

        assertThatThrownBy(() -> service.checkoutLine(request(10L, 11L), target.lineId(), actor))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(PaymentApprovalErrorCode.REQUIRED));
        verifyNoInteractions(access, charges, approvals);
    }

    @Test
    void 送信開始済み明細が再照合で対象外なら結果未確定のまま止める() {
        var line = savedLine(10L, approvedLine(10L), null);
        useBatch(List.of(line));
        useExistingAttempt(line, "SENDING");
        when(singles.quoteBatchLine(10L, 1L, actor, 0L))
                .thenThrow(new BusinessException(PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND));

        assertThatThrownBy(() -> service.checkoutLine(request(10L), line.lineId(), actor))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(PaymentApprovalErrorCode.REQUIRED));
        verify(attempts, never()).abandonReserved(any(), any(), any());
        verifyNoInteractions(access, charges);
    }

    @Test
    void 送信開始済み明細が決済窓口で対象外なら結果未確定のまま止める() {
        var line = savedLine(10L, approvedLine(10L), null);
        useBatch(List.of(line));
        useExistingAttempt(line, "SENDING");
        when(singles.quoteBatchLine(10L, 1L, actor, 0L)).thenReturn(line.original());
        String stripeKey = "approval-" + line.lineId();
        when(charges.hasExistingIdempotencyKey(stripeKey)).thenReturn(true);
        when(access.createApprovedConnectCheckout(10L, 1L, 1L, stripeKey, line.original().snapshot()))
                .thenThrow(new BusinessException(PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND));

        assertThatThrownBy(() -> service.checkoutLine(request(10L), line.lineId(), actor))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(PaymentApprovalErrorCode.REQUIRED));
        verify(attempts, never()).abandonReserved(any(), any(), any());
        verify(attempts, never()).recordPayment(any(), any());
    }

    @Test
    void 未送信の予約が行ロック下で対象外なら明細単位の対象外として扱う() {
        var line = savedLine(10L, approvedLine(10L), null);
        useBatch(List.of(line));
        useExistingAttempt(line, "RESERVED");
        when(singles.quoteBatchLine(10L, 1L, actor, null))
                .thenThrow(new BusinessException(PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND));

        assertThatThrownBy(() -> service.checkoutLine(request(10L), line.lineId(), actor))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND));
        verify(attempts).abandonReserved(line.lineId(), actor, "batch-" + approvalId + "-" + line.lineId());
        verifyNoInteractions(access, charges);
    }

    private void useExistingAttempt(MemberPaymentBatchAttemptService.Line line, String state) {
        var attempt = new MemberPaymentApprovalAttemptService.Attempt(line.lineId(), 1L, line.beneficiaryId(),
                line.itemId(), actor.sessionHash(), "key-hash", approved, line.original().snapshot(), null,
                state, "SENDING".equals(state) ? Instant.now() : null);
        when(attempts.find(line.lineId())).thenReturn(attempt);
        when(attempts.startSending(eq(line.lineId()), any())).thenAnswer(invocation -> {
            Consumer<MemberPaymentApprovalAttemptService.Attempt> validate = invocation.getArgument(1);
            validate.accept(attempt);
            return attempt;
        });
    }

    private MemberPaymentBatchApprovalService.Request request(Long... itemIds) {
        return new MemberPaymentBatchApprovalService.Request(java.util.Arrays.stream(itemIds)
                .map(item -> new MemberPaymentBatchApprovalService.Selection(1L, item)).toList(),
                approvalId, null, null);
    }

    private MemberPaymentBatchAttemptService.Line savedLine(long item, MemberPaymentApprovalService.BatchLine original,
                                                              Long paymentId) {
        return new MemberPaymentBatchAttemptService.Line(UUID.randomUUID(), 1L, item, original, paymentId);
    }

    private void useBatch(List<MemberPaymentBatchAttemptService.Line> lines) {
        when(batches.findOwned(approvalId, actor)).thenReturn(new MemberPaymentBatchAttemptService.Batch(
                approvalId, actor.userId(), actor.sessionHash(), approved, lines));
    }

    private void useSettledAttempt(MemberPaymentBatchApprovalService.Selection valid) {
        useBatch(List.of(savedLine(valid.paymentItemId(), approvedLine(valid.paymentItemId()), 123L)));
    }

    private MemberPaymentApprovalService.BatchLine approvedLine(Long item) {
        var prepared = new MemberPaymentApprovalService.Prepared(null, item, "会費", 1L,
                "受益者", "受領者", 1000L, 25L, 1025L, "JPY");
        var snapshot = new ApprovedChargeSnapshot(1025L, "JPY", UUID.randomUUID(),
                "acct_test", null, false, 50L, FeePolicy.defaultPolicy(), 0L);
        return new MemberPaymentApprovalService.BatchLine(prepared, approved, snapshot, false);
    }
}
