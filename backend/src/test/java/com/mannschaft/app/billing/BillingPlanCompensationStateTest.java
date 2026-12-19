package com.mannschaft.app.billing;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BillingPlanCompensationStateTest {
    @Test void 未署名や別の支払を成功として扱わない() {
        var s = BillingPlanCompensationState.WAITING_PAYMENT;
        assertThatThrownBy(() -> s.advance(BillingPlanCompensationState.Event.PAYMENT_UNVERIFIED))
                .isInstanceOf(IllegalStateException.class);
        assertThat(s.advance(BillingPlanCompensationState.Event.MATCHED_SIGNED_PAYMENT))
                .isEqualTo(BillingPlanCompensationState.PAID);
    }
    @Test void 切替結果不明では返金できず照合後に成功へ収束する() {
        var unknown = BillingPlanCompensationState.PAID
                .advance(BillingPlanCompensationState.Event.START_SWITCH)
                .advance(BillingPlanCompensationState.Event.SWITCH_OUTCOME_UNKNOWN);
        assertThatThrownBy(() -> unknown.advance(BillingPlanCompensationState.Event.START_REFUND))
                .isInstanceOf(IllegalStateException.class);
        assertThat(unknown.advance(BillingPlanCompensationState.Event.SWITCH_CONFIRMED))
                .isEqualTo(BillingPlanCompensationState.SWITCHED);
    }
    @Test void 確実に切替不能な同一試行だけ返金し不明なら照合する() {
        var refunding = BillingPlanCompensationState.SWITCH_UNKNOWN
                .advance(BillingPlanCompensationState.Event.SWITCH_DEFINITELY_IMPOSSIBLE)
                .advance(BillingPlanCompensationState.Event.START_REFUND);
        var unknown = refunding.advance(BillingPlanCompensationState.Event.REFUND_OUTCOME_UNKNOWN);
        assertThatThrownBy(() -> unknown.advance(BillingPlanCompensationState.Event.START_REFUND))
                .isInstanceOf(IllegalStateException.class);
        var refunded = unknown.advance(BillingPlanCompensationState.Event.REFUND_CONFIRMED);
        assertThat(refunded).isEqualTo(BillingPlanCompensationState.REFUNDED);
        assertThatThrownBy(() -> refunded.advance(BillingPlanCompensationState.Event.START_REFUND))
                .isInstanceOf(IllegalStateException.class);
    }
}
