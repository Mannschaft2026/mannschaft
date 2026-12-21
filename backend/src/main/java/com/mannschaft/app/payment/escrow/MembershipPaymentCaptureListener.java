package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.payment.escrow.event.EscrowCapturedEvent;
import com.mannschaft.app.payment.service.MemberPaymentService;
import com.mannschaft.app.payment.service.MembershipSubscriptionService;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.UUID;

/**
 * エスクローの売上確定・仕訳と同じ決済トランザクションで、会費と初回継続加入のDB状態を反映する。
 * Stripe操作や通知配送は行わない。確定済みトランザクションへの書込みや親接続を保持したままの別TXを避ける。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MembershipPaymentCaptureListener {

    private final MemberPaymentService memberPaymentService;
    /** F08.9 P5 第三波: 初回単発 charge CAPTURED 由来の継続課金 PENDING→ACTIVE 化（案b の唯一の活性化点）。 */
    private final MembershipSubscriptionService membershipSubscriptionService;

    /**
     * escrow の CAPTURED イベントを受けて、会費（MEMBERSHIP）の member_payment を PENDING→PAID に反映する。
     *
     * <p><b>F08.9 P5 第三波（継続課金の活性化）:</b> PAID 反映の戻り値が継続課金 ID（連結 member_payment が
     * {@code membership_subscription_id} を持つ＝初回単発 charge 由来）の場合、続けて
     * {@link MembershipSubscriptionService#activateOnInitialChargeIfPending} を呼び PENDING→ACTIVE 化する。
     * これが案b における PENDING→ACTIVE の<b>唯一の発火点</b>（Webhook 側は活性化しない）。単発会費（subscription
     * 連結なし）は戻り値 null で活性化は走らない。</p>
     *
     * @param event CAPTURED イベント（escrowTransactionId / sourceKind）
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めるとエスクロー確定済みの会費が実決済に反映されず、DB 上は確定・決済は未実行という乖離が残る")
    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void onEscrowCaptured(EscrowCapturedEvent event) {
        if (event.sourceKind() != EscrowSourceKind.MEMBERSHIP) {
            // 会費以外（謝礼の払出等）は member_payments 反映の対象外。
            return;
        }
        log.info("会費 CAPTURED → PAID 反映を起動: escrowId={}", event.escrowTransactionId());
        try {
            UUID membershipSubscriptionId = memberPaymentService.applyMembershipPaidByEscrow(event.escrowTransactionId());
            if (membershipSubscriptionId != null) {
                membershipSubscriptionService.activateOnInitialChargeIfPending(membershipSubscriptionId);
            }
        } catch (RuntimeException failure) {
            // 売上確定と会費の反映を一緒にロールバックし、platform Webhook は安全に再送を要求する。
            throw new StripeWebhookRetryableException("会費の売上確定を反映できませんでした", failure);
        }
    }
}
