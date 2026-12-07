package com.mannschaft.app.payment.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.payment.MembershipBillingErrorCode;
import com.mannschaft.app.payment.MembershipSubscriptionStatus;
import com.mannschaft.app.payment.dto.MembershipSubscriptionResponse;
import com.mannschaft.app.payment.entity.MembershipSubscriptionEntity;
import com.mannschaft.app.payment.repository.MembershipSubscriptionRepository;
import com.mannschaft.app.payment.service.MembershipUserCancelTxService.CompleteOutcome;
import com.mannschaft.app.payment.service.MembershipUserCancelTxService.PreparedCancel;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.stripe.exception.StripeException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * 利用者（払い手本人・後見保護者）による継続課金の期末解約（{@code DELETE /api/v1/membership-subscriptions/{id}}・
 * 設計書 02 §4.1）のオーケストレータ（CMP-261203-2043）。
 *
 * <p>期末まで利用可・日割り返金なし。応答に期末日（{@code current_period_end}）を含め「○月○日まで利用可」を明示する
 * （04 §2）。応答 DTO・OpenAPI は従来（{@code MembershipSubscriptionService#cancel} だった頃）と同じ。</p>
 *
 * <h2>意図先行の 3 段</h2>
 * <p><b>本クラスはトランザクションを持たない</b>（Stripe 呼び出しを DB トランザクションの外に置く・手本:
 * {@link MembershipEligibilityLossRunner}）。</p>
 * <ol>
 *   <li>判定（不在 404 → 権原 404 → 状態 409 → Stripe 未連結 409。順序は従来どおり）。権原
 *       （{@link MembershipSubscriptionService#isPayerOrGuardian}・払い手本人 or 受益者の後見保護者・CMP-261203-2305）は
 *       保護者リンクなど他ドメインを読むため、トランザクションの外で評価する。無権原と不在はどちらも 404
 *       {@code SUBSCRIPTION_NOT_FOUND} で status・code・message が完全一致する（存在オラクルを作らない）。</li>
 *   <li>tx1（{@link MembershipUserCancelTxService#prepare}）: 行ロックの下で同じ判定をやり直し、評価の根拠になった
 *       払い手・受益者が変わっていないことを確かめ、利用者解約の意図（{@code user_cancel_intent_id}）を記録する。
 *       意図が残っていれば再利用する。</li>
 *   <li>Stripe: {@code cancel_at_period_end=true}。冪等キーは {@code sub-cancel-{意図}}（再試行は同じキーで収束する）。</li>
 *   <li>tx2（{@link MembershipUserCancelTxService#complete}）: 行ロック → 世代の照合 → ACTIVE/PAST_DUE の再検証 →
 *       USER の確定（ELIGIBILITY_LOST は上書きしない）→ 期末日 → 意図の消去 → 払い手退会の作業行の無効化。</li>
 * </ol>
 *
 * <h2>失敗時</h2>
 * <p>tx2 が失敗したら 5xx を返し、意図は残す。利用者の再試行（同じ冪等キー）・{@code customer.subscription.updated}
 * （{@link MembershipSubscriptionWebhookService#handleSubscriptionUpdatedIfMembership}）・日次整合バッチ
 * （{@link MembershipUserCancelRunner}）のいずれかが DB を USER で確定する。tx2 の行ロックは
 * {@code customer.subscription.deleted} と直列化するため、並行時も最終状態は CANCELLED になる（lost update を起こさない）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MembershipUserCancelService {

    private final MembershipSubscriptionRepository membershipSubscriptionRepository;
    /** 権原判定の正本（{@link MembershipSubscriptionService#isPayerOrGuardian}）。 */
    private final MembershipSubscriptionService membershipSubscriptionService;
    private final MembershipUserCancelTxService txService;
    private final StripePaymentProvider stripePaymentProvider;

    /**
     * 継続課金を期末解約予約する。
     *
     * @param subscriptionId 継続課金 ID
     * @param actorUserId    操作者（呼出側で SecurityUtils 解決・払い手本人 or 後見保護者）
     * @return 期末解約予約後の継続課金（cancelAtPeriodEnd=true・currentPeriodEnd に期末日）
     * @throws BusinessException 不在・無権原（404 {@code SUBSCRIPTION_NOT_FOUND}）、ACTIVE/PAST_DUE でない・Stripe 未連結
     *                           （409 {@code SUBSCRIPTION_NOT_ACTIVE}）、意図が振り直されていた（500 {@code COMMON_999}）
     */
    public MembershipSubscriptionResponse cancel(UUID subscriptionId, Long actorUserId) {
        MembershipSubscriptionEntity subscription = membershipSubscriptionRepository
                .findByIdAndDeletedAtIsNull(subscriptionId)
                .orElseThrow(() -> new BusinessException(MembershipBillingErrorCode.SUBSCRIPTION_NOT_FOUND));

        // 認可: 払い手本人 or 受益者の後見保護者（サブスク所有権・03 §1）。無権原は不在と同一の 404。
        if (!membershipSubscriptionService.isPayerOrGuardian(
                actorUserId, subscription.getPayerUserId(), subscription.getBeneficiaryUserId())) {
            log.info("継続課金 解約 拒否（所有者/後見でない）: subscriptionId={}, actor={}, payer={}",
                    subscriptionId, actorUserId, subscription.getPayerUserId());
            throw new BusinessException(MembershipBillingErrorCode.SUBSCRIPTION_NOT_FOUND);
        }
        // Entity の不変条件（ACTIVE/PAST_DUE のみ予約可）。それ以外は 409（SUBSCRIPTION_NOT_ACTIVE）。
        if (subscription.getStatus() != MembershipSubscriptionStatus.ACTIVE
                && subscription.getStatus() != MembershipSubscriptionStatus.PAST_DUE) {
            throw new BusinessException(MembershipBillingErrorCode.SUBSCRIPTION_NOT_ACTIVE);
        }
        // stripe_subscription_id 未連結は整合性異常として 409。
        if (subscription.getStripeSubscriptionId() == null) {
            log.warn("継続課金 解約 不能（stripe_subscription_id 未連結・異常）: subscriptionId={}", subscriptionId);
            throw new BusinessException(MembershipBillingErrorCode.SUBSCRIPTION_NOT_ACTIVE);
        }

        // tx1: 行ロックの下で判定をやり直し、意図を記録する（Stripe より先）。
        PreparedCancel prepared = txService.prepare(
                subscriptionId, subscription.getPayerUserId(), subscription.getBeneficiaryUserId());

        // Stripe: 冪等キーは意図ごと（再試行は同じ意図＝同じキーで同じ操作として収束する）。
        StripePaymentProvider.SubscriptionInfo subInfo;
        try {
            subInfo = stripePaymentProvider.cancelSubscriptionAtPeriodEnd(
                    prepared.stripeSubscriptionId(), "sub-cancel-" + prepared.intentId());
        } catch (RuntimeException e) {
            // 確定的なエラー（再試行しても同じ 4xx）は、意図を残すと再試行が同じ冪等キーで同じエラーを受け続ける。
            // 意図を消し、利用者の再試行が新しい意図＝新しい冪等キーで送り直せるようにする（検分 major-3(b)）。
            // 一時的な失敗（5xx・接続断・429・409）は意図を残し、同じキーで再送して収束させる。例外は握り潰さない。
            if (isDeterministicStripeError(e) && txService.abandonIntent(subscriptionId, prepared.intentId())) {
                log.warn("継続課金 解約: Stripe が確定的なエラーを返したため意図を消しました（再試行は新しい冪等キーで送ります） "
                        + "subscriptionId={}, intent={}", subscriptionId, prepared.intentId());
            }
            throw e;
        }

        // tx2: 行ロック → 世代の照合 → 再検証 → 確定。失敗は握り潰さず 5xx にする（意図は残る）。
        CompleteOutcome outcome;
        try {
            outcome = txService.complete(subscriptionId, prepared.intentId(),
                    subInfo != null ? subInfo.currentPeriodEnd() : null);
        } catch (RuntimeException e) {
            log.error("継続課金 解約: Stripe は期末解約を受け付けましたが DB の確定に失敗しました。意図を残します"
                            + "（再試行・updated webhook・日次整合が USER で確定します） subscriptionId={}, intent={}",
                    subscriptionId, prepared.intentId(), e);
            throw e;
        }
        switch (outcome) {
            case CONFIRMED, ALREADY_CONFIRMED -> { }
            case NOT_ACTIVE -> throw new BusinessException(MembershipBillingErrorCode.SUBSCRIPTION_NOT_ACTIVE);
            case NOT_FOUND -> throw new BusinessException(MembershipBillingErrorCode.SUBSCRIPTION_NOT_FOUND);
            case SUPERSEDED -> {
                log.error("継続課金 解約: 意図が振り直されていたため確定できませんでした（再試行で収束します） "
                        + "subscriptionId={}, intent={}", subscriptionId, prepared.intentId());
                throw new BusinessException(CommonErrorCode.COMMON_999);
            }
            default -> throw new IllegalStateException("未知の結末: " + outcome);
        }

        MembershipSubscriptionEntity result = membershipSubscriptionRepository.findByIdAndDeletedAtIsNull(subscriptionId)
                .orElseThrow(() -> new BusinessException(MembershipBillingErrorCode.SUBSCRIPTION_NOT_FOUND));
        log.info("継続課金 期末解約予約: subscriptionId={}, stripeSub={}, periodEnd={}",
                subscriptionId, result.getStripeSubscriptionId(), result.getCurrentPeriodEnd());
        return MembershipSubscriptionResponse.from(result);
    }

    /**
     * 再試行しても結果が変わらない Stripe のエラーか（例外の原因をたどって {@link StripeException} の HTTP 状態を見る）。
     *
     * <p>4xx のうち、409（同じ冪等キーの同時実行）と 429（レート制限）は一時的なので除く。原因が Stripe の例外でない
     * もの（接続断など）や 5xx は一時的とみなす。</p>
     */
    static boolean isDeterministicStripeError(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof StripeException stripe) {
                Integer status = stripe.getStatusCode();
                return status != null && status >= 400 && status < 500 && status != 409 && status != 429;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }
}
