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
import com.mannschaft.app.payment.escrow.ApprovedChargeSnapshot;
import com.mannschaft.app.payment.escrow.ConnectChargeService;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class MemberPaymentLegacyBatchCheckoutTest {

    private final MemberPaymentBatchApprovalService carts = mock(MemberPaymentBatchApprovalService.class);
    private final MemberPaymentBatchAttemptService batches = mock(MemberPaymentBatchAttemptService.class);
    private final MemberPaymentApprovalService singles = mock(MemberPaymentApprovalService.class);
    private final PaymentApprovalService approvals = mock(PaymentApprovalService.class);
    private final ConnectChargeService charges = mock(ConnectChargeService.class);
    private final MemberPaymentBatchCheckoutService service = new MemberPaymentBatchCheckoutService(carts, batches,
            mock(MemberPaymentApprovalAttemptService.class), singles, mock(PaymentItemAccessFacade.class),
            approvals, charges, mock(StringRedisTemplate.class));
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
        when(carts.quote(List.of(valid), actor, Map.of(valid, 0L)))
                .thenReturn(new MemberPaymentBatchApprovalService.Cart(approved, List.of(approvedLine()), null));

        var response = service.checkoutLegacy(new BulkCheckoutRequest(1L, List.of(11L, 10L), approvalId), actor);

        assertThat(response.results()).containsExactly(
                BulkCheckoutResultItem.skipped(11L, "ITEM_NOT_FOUND"),
                BulkCheckoutResultItem.checkedOut(10L));
        verifyNoInteractions(approvals, charges);
    }

    @Test
    void 購入可能になった明細は古い承認へ加えない() {
        var valid = new MemberPaymentBatchApprovalService.Selection(1L, 10L);
        var newlyEligible = new MemberPaymentBatchApprovalService.Selection(1L, 11L);
        useSettledAttempt(valid);
        when(carts.quote(List.of(valid, newlyEligible), actor, Map.of(valid, 0L)))
                .thenThrow(new BusinessException(PaymentApprovalErrorCode.REQUIRED));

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

    private void useSettledAttempt(MemberPaymentBatchApprovalService.Selection valid) {
        var line = new MemberPaymentBatchAttemptService.Line(UUID.randomUUID(), valid.beneficiaryUserId(),
                valid.paymentItemId(), approvedLine(), 123L);
        when(batches.findOwned(approvalId, actor))
                .thenReturn(new MemberPaymentBatchAttemptService.Batch(approvalId, actor.userId(),
                        actor.sessionHash(), approved, List.of(line)));
    }

    private MemberPaymentApprovalService.BatchLine approvedLine() {
        var prepared = new MemberPaymentApprovalService.Prepared(null, 10L, "会費", 1L,
                "受益者", "受領者", 1000L, 25L, 1025L, "JPY");
        var snapshot = new ApprovedChargeSnapshot(1025L, "JPY", UUID.randomUUID(),
                "acct_test", null, false, 50L, FeePolicy.defaultPolicy(), 0L);
        return new MemberPaymentApprovalService.BatchLine(prepared, approved, snapshot, false);
    }
}
