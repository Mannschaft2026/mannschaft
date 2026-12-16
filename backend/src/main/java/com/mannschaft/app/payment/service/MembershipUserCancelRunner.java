package com.mannschaft.app.payment.service;

import com.mannschaft.app.payment.service.MembershipEligibilityLossRunner.EvaluationContext;
import com.mannschaft.app.payment.service.MembershipUserCancelTxService.IntentSnapshot;
import com.mannschaft.app.payment.service.MembershipUserCancelTxService.ReconcileOutcome;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * 利用者の期末解約の意図（{@code user_cancel_intent_id}）を日次整合で収束させるオーケストレータ（CMP-261203-2043）。
 *
 * <p><b>トランザクションを持たない。</b>Stripe の実状態の読み直しを DB トランザクションの外で行い、確定は
 * {@link MembershipUserCancelTxService#reconcileIntent}（行ロック・{@code REQUIRES_NEW}）に任せる
 * （手本: {@link MembershipEligibilityLossRunner}）。日次整合バッチ（{@link MembershipEligibilityLossService}）が
 * 予約中の契約を評価するたびに、適格喪失の再判定より<b>先に</b>呼ぶ。</p>
 *
 * <ul>
 *   <li>意図あり かつ Stripe=予約中 → USER で確定する（解約 API の tx2 が失敗した取り残しの回収）。</li>
 *   <li>意図あり かつ Stripe=予約なし → 期限（既定 24 時間）を過ぎた意図は消して WARN。期限内は待つ
 *       （利用者の再試行が同じ冪等キーで収束しうる）。</li>
 *   <li>Stripe 側が終端・不在 → WARN だけにする（CMP-261203-2156 の範囲）。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MembershipUserCancelRunner {

    /** Stripe 側が終端・不在のときの WARN の接頭辞（CMP-261203-2156 で扱う範囲の検索キー）。 */
    static final String STRIPE_TERMINAL_WARN = "利用者解約[STRIPE_TERMINAL]";

    private final MembershipUserCancelTxService txService;
    private final StripePaymentProvider stripePaymentProvider;
    @Qualifier("wallClock")
    private final Clock wallClock;

    /** Stripe が予約しないまま利用者解約の意図を残しておく期限（Stripe の冪等キーの保持期間に合わせる）。 */
    @Value("${mannschaft.payment.user-cancel.intent-expire-after:PT24H}")
    private Duration intentExpireAfter = Duration.ofHours(24);

    /**
     * 契約 1 件の利用者解約の意図を Stripe の実状態と突き合わせる。意図が無ければ何もしない（Stripe も呼ばない）。
     *
     * @param subscriptionId 契約 ID
     * @param context        日次整合の評価文脈（Stripe の連続失敗の計数に使う）
     * @return 結末
     * @throws RuntimeException Stripe の読み直し（終端・不在以外）または DB 確定に失敗した場合（次回が拾い直す）
     */
    public ReconcileOutcome reconcileIntent(UUID subscriptionId, EvaluationContext context) {
        Optional<IntentSnapshot> found = txService.findPendingIntent(subscriptionId);
        if (found.isEmpty()) {
            return ReconcileOutcome.NOT_APPLICABLE;
        }
        IntentSnapshot snapshot = found.get();
        StripePaymentProvider.SubscriptionDetail detail;
        try {
            detail = stripePaymentProvider.retrieveSubscriptionDetail(snapshot.stripeSubscriptionId());
            context.recordStripeSuccess();
        } catch (RuntimeException e) {
            if (MembershipEligibilityLossRunner.isTerminalStripeError(e)) {
                warnStripeTerminal(snapshot);
                return ReconcileOutcome.NOT_APPLICABLE;
            }
            context.recordStripeFailure();
            throw e;
        }
        if (detail == null || "canceled".equals(detail.status()) || "incomplete_expired".equals(detail.status())) {
            warnStripeTerminal(snapshot);
            return ReconcileOutcome.NOT_APPLICABLE;
        }
        return txService.reconcileIntent(subscriptionId, snapshot.intentId(), detail, Instant.now(wallClock),
                intentExpireAfter);
    }

    private void warnStripeTerminal(IntentSnapshot snapshot) {
        log.warn(STRIPE_TERMINAL_WARN + " Stripe 側のサブスクが存在しない（または終端済み）ため、利用者解約の意図を突き合わせません"
                        + "（CMP-261203-2156 の範囲。状態が続く間は翌日以降も出ます） subscriptionId={}, stripeSub={}",
                snapshot.subscriptionId(), snapshot.stripeSubscriptionId());
    }
}
