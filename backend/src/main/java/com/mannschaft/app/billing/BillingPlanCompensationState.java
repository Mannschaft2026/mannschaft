package com.mannschaft.app.billing;

/** 未接続の状態機械。証跡の署名・取引一致と永続 CAS は呼出側の責務。 */
enum BillingPlanCompensationState {
    WAITING_PAYMENT, PAID, SWITCH_CALLING, SWITCH_UNKNOWN, SWITCHED,
    SWITCH_IMPOSSIBLE, REFUND_CALLING, REFUND_UNKNOWN, REFUNDED;

    enum Event {
        PAYMENT_UNVERIFIED, MATCHED_SIGNED_PAYMENT, START_SWITCH, SWITCH_OUTCOME_UNKNOWN,
        SWITCH_CONFIRMED, SWITCH_DEFINITELY_IMPOSSIBLE, START_REFUND,
        REFUND_OUTCOME_UNKNOWN, REFUND_CONFIRMED
    }

    BillingPlanCompensationState advance(Event event) {
        BillingPlanCompensationState next = switch (this) {
            case WAITING_PAYMENT -> event == Event.MATCHED_SIGNED_PAYMENT ? PAID : null;
            case PAID -> event == Event.START_SWITCH ? SWITCH_CALLING : null;
            case SWITCH_CALLING, SWITCH_UNKNOWN -> switch (event) {
                case SWITCH_OUTCOME_UNKNOWN -> SWITCH_UNKNOWN;
                case SWITCH_CONFIRMED -> SWITCHED;
                case SWITCH_DEFINITELY_IMPOSSIBLE -> SWITCH_IMPOSSIBLE;
                default -> null;
            };
            case SWITCH_IMPOSSIBLE -> event == Event.START_REFUND ? REFUND_CALLING : null;
            case REFUND_CALLING, REFUND_UNKNOWN -> switch (event) {
                case REFUND_OUTCOME_UNKNOWN -> REFUND_UNKNOWN;
                case REFUND_CONFIRMED -> REFUNDED;
                default -> null;
            };
            case SWITCHED, REFUNDED -> null;
        };
        if (next == null) throw new IllegalStateException("許可されていないプラン変更の状態遷移");
        return next;
    }
}
