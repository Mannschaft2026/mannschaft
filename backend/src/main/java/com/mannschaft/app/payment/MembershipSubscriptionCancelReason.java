package com.mannschaft.app.payment;

/**
 * 継続課金（membership_subscriptions）の期末解約が<b>なぜ予約されたか</b>（{@code cancel_reason}・CMP-261203-1520）。
 *
 * <p>{@code cancel_at_period_end} は boolean 1 つで由来を区別できない。退会取消の復旧が「本人の明示解約」を
 * 戻してしまわないよう、また利用者画面が「所属終了により○月○日で終了」と正しく表示できるよう、由来を持たせる。
 * {@code cancel_at_period_end=false} のときは常に {@code NULL}。</p>
 *
 * <p>DB は {@code VARCHAR(32) NULL}。</p>
 */
public enum MembershipSubscriptionCancelReason {

    /** 払い手本人（または後見保護者）が明示的に解約した。上書きしない。 */
    USER,

    /** 払い手の退会に伴い、退会処理が予約した。退会取消で解除される。 */
    PAYER_WITHDRAWAL,

    /** 受益者がスコープの適格（所属・会員区分・スコープの存続）を失ったため予約した。再加入は新規加入。 */
    ELIGIBILITY_LOST
}
