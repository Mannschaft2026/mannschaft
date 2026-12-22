package com.mannschaft.app.payment.service;

import com.mannschaft.app.common.UuidV7;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.payment.MembershipSubscriptionCancelReason;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.service.MembershipEligibilityLossTxService.ApplyOutcome;
import com.mannschaft.app.payment.service.MembershipEligibilityLossTxService.Snapshot;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.team.service.TeamService;
import com.stripe.exception.StripeException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 受益者の適格喪失による期末解約を<b>契約 1 件ぶん</b>処理するオーケストレータ（CMP-261203-1520）。
 *
 * <p><b>本クラスに {@code @Transactional} は付けない。</b>適格判定（他ドメインの Repository に届く）と Stripe 呼び出しを
 * トランザクションの外に置き、DB 区間だけを {@link MembershipEligibilityLossTxService}（別 Bean・{@code REQUIRES_NEW}）に
 * 任せる。手順は意図の永続化 → Stripe → DB 確定（利用者の解約 {@code MembershipUserCancelService#cancel}・CMP-261203-2043 も同型）:</p>
 * <pre>
 *   snapshot（読み取り）→ 適格判定（tx 外）→ 意図の永続化（prepareIntent）→ Stripe cancel_at_period_end=true
 *   （冪等キーは試行ごとに新しい）→ apply（行ロック・意図の世代照合・再検証・反映・意図の消去）
 * </pre>
 * <p>Stripe が失敗したら DB の予約は変えない（意図だけが残る）。次回の再判定（イベント・日次バッチ）が同じ意図を引き継いで
 * 拾い直す。Stripe 成功後に DB が失敗しても意図が残るので、次回は DB だけが追いつく（Stripe の true は状態として冪等）。
 * その間に受益者が適格を取り戻した場合は、意図が残っていれば Stripe へ false を発行して揃える
 * （予告なしの期末解約を防ぐ・CMP-261203-1520 S1）。払い手退会の復旧（RESTORING）の最中は触らず次回へ回す（M1）。</p>
 *
 * <p>日次整合バッチ（{@code verifyStripe=true}）は、DB が予約中の契約の Stripe 実状態も突き合わせる（再検分の安全網）。
 * 突き合わせは Stripe を先に読み、ずれのあった契約だけを意図に載せる（行ロックの下で「DB=予約中・復旧中でない」を再確認して
 * 意図を記録 → true を送る → 自分で作った意図なら消す）ため、払い手退会の復旧と競合しても次回に収束する（MF-A）。ずれの無い契約には
 * 書き込みもロックも掛けない。Stripe 側が終端・不在（404・{@code incomplete_expired}）の契約は true を送らず、同じ回では
 * 再試行もしない（固定接頭辞付きの WARN のみ・SF-E）。</p>
 *
 * <p>例外は外へ投げない（1 件の失敗で他契約の処理を止めない）。失敗は必ず ERROR ログに残す。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MembershipEligibilityLossRunner {

    private final MembershipEligibilityLossTxService txService;
    private final PaymentBeneficiaryEligibilityGate eligibilityGate;
    private final PaymentBeneficiarySettingService beneficiarySettingService;
    private final StripePaymentProvider stripePaymentProvider;
    private final TeamService teamService;
    private final OrganizationService organizationService;
    @Qualifier("wallClock")
    private final Clock wallClock;

    /**
     * 払い手退会の復旧（RESTORING）がこの時間を超えて残っているとき ERROR を出す（監視用）。復旧は数秒で終わる処理のため、
     * 長く残るのは Stripe 失敗・プロセス停止で作業行が取り残された徴候（払い手退会の再試行バッチが拾い直す前提）。
     */
    @Value("${mannschaft.payment.eligibility.restoring-warn-after:PT1H}")
    private Duration restoringWarnAfter = Duration.ofHours(1);

    /**
     * Stripe 側に存在しない・終端している契約を見つけたときの WARN の<b>固定の接頭辞</b>（監視で拾う）。
     * 同じ回では再試行しないが、状態が続く間は翌日以降の日次整合でも毎回出る（DB 側を終端化する経路は別件）。
     */
    static final String STRIPE_TERMINAL_WARN = "適格喪失[STRIPE_TERMINAL]";

    /** 1 件ぶんの処理結果。 */
    public enum Outcome {
        /** 対象外（ACTIVE/PAST_DUE でない・消滅・既に予約済みで変更不要）。 */
        NOT_APPLICABLE,
        /** 受益者は今も適格。何もしない（残っていた発行の意図があれば Stripe を揃えて消した）。 */
        ELIGIBLE,
        /** 受益者に GDPR 退会が保留中。即時解約が優先されるため処理しない。 */
        SKIPPED,
        /** 期末解約を予約した（または由来を ELIGIBILITY_LOST へ上書きした）。 */
        SCHEDULED,
        /** 払い手退会の復旧が進行中などで見送った。何も変えず、次回の再判定が拾い直す。 */
        DEFERRED,
        /** 失敗した（次回の再判定が拾い直す）。 */
        FAILED
    }

    /**
     * 1 回の再判定の間だけ有効な文脈。保留中の退会者の集合・スコープの存続状態・スコープの「会員のみ」設定を
     * 使い回し、契約ごとの問い合わせ（N+1）を避ける。
     */
    public static final class EvaluationContext {
        private final Set<Long> pendingWithdrawalUserIds;
        private final Map<String, Boolean> scopeActive = new HashMap<>();
        private final Map<String, Boolean> memberOnly = new HashMap<>();
        private int consecutiveStripeFailures;

        public EvaluationContext(Set<Long> pendingWithdrawalUserIds) {
            this.pendingWithdrawalUserIds = pendingWithdrawalUserIds;
        }

        /** Stripe 呼び出しが（終端・不在の 4xx を除いて）連続で失敗した回数。成功で 0 に戻る。日次バッチが打ち切りの判断に使う。 */
        public int consecutiveStripeFailures() {
            return consecutiveStripeFailures;
        }

        /** Stripe 呼び出しの失敗を数える（日次バッチの打ち切り判断用。単体テストが障害を再現するためにも使う）。 */
        public void recordStripeFailure() {
            consecutiveStripeFailures++;
        }

        void recordStripeSuccess() {
            consecutiveStripeFailures = 0;
        }

        boolean isWithdrawalPending(Long userId) {
            return pendingWithdrawalUserIds.contains(userId);
        }
    }

    /** 契約 1 件を再判定し、適格を失っていれば期末解約を予約する（イベント経路。Stripe の実状態の突き合わせはしない）。 */
    public Outcome process(UUID subscriptionId, EvaluationContext context) {
        return process(subscriptionId, context, false);
    }

    /**
     * 契約 1 件を再判定する。
     *
     * @param verifyStripe true（日次整合バッチ）なら、DB が予約中の契約について Stripe の実状態を取得して突き合わせ、
     *                     Stripe が予約なしなら新しい冪等キーで true を送り直す（再検分の安全網。どの窓が漏れても
     *                     翌日には揃う）。イベント経路は false（Stripe の取得を増やさない）。
     */
    public Outcome process(UUID subscriptionId, EvaluationContext context, boolean verifyStripe) {
        try {
            return doProcess(subscriptionId, context, verifyStripe);
        } catch (Exception e) {
            log.error("適格喪失の期末解約: 処理に失敗しました（次回の再判定が拾い直します） subscriptionId={}",
                    subscriptionId, e);
            return Outcome.FAILED;
        }
    }

    private Outcome doProcess(UUID subscriptionId, EvaluationContext context, boolean verifyStripe) {
        Optional<Snapshot> found = txService.snapshot(subscriptionId);
        if (found.isEmpty()) {
            return Outcome.NOT_APPLICABLE;
        }
        Snapshot snapshot = found.get();

        // 安全網: DB が予約中（由来を問わない）なら Stripe の実状態と突き合わせる。払い手退会の復旧の最中は、
        // Stripe が false なのが意図した途中状態なので対象外。突き合わせの失敗は適格の判定を止めない（SF-D。
        // PAYER_WITHDRAWAL から ELIGIBILITY_LOST への上書きなど、DB だけで済む判定は続ける）。
        if (verifyStripe && snapshot.cancelAtPeriodEnd()) {
            if (snapshot.restoreInProgress()) {
                warnWhenRestoreStuck(subscriptionId);
            } else {
                resyncStripeWhenBehind(snapshot, context);
            }
        }

        // 本人の明示解約・適格喪失で予約済みなら、判定も Stripe も不要（冪等・Stripe を呼ばない）。
        // 残っていた発行の意図は、その予約が Stripe にも入っている（本人の解約・先行の確定）ので不要になる。
        if (snapshot.cancelAtPeriodEnd()
                && snapshot.cancelReason() != MembershipSubscriptionCancelReason.PAYER_WITHDRAWAL
                && snapshot.cancelReason() != null) {
            if (snapshot.eligibilityCancelIntentId() != null) {
                txService.clearIntent(subscriptionId, snapshot.eligibilityCancelIntentId());
            }
            return Outcome.NOT_APPLICABLE;
        }
        // 受益者本人の GDPR 退会が保留中なら、退会処理の即時解約が優先される（二重に動かさない）。
        if (context.isWithdrawalPending(snapshot.beneficiaryUserId())) {
            log.info("適格喪失の期末解約: 受益者の退会が保留中のため処理しません subscriptionId={}", subscriptionId);
            return Outcome.SKIPPED;
        }
        if (isEligible(snapshot, context)) {
            alignStripeWhenIntentRemains(snapshot, context);
            return Outcome.ELIGIBLE;
        }

        // 払い手退会の復旧（Stripe を false にして DB を外す途中）の最中は触らない（M1）。確定側
        // （apply）も行ロックの下で同じ判定を再検証する。
        if (snapshot.restoreInProgress()) {
            log.info("適格喪失の期末解約: 払い手退会の復旧が進行中のため見送ります（次回の再判定が拾い直します） "
                    + "subscriptionId={}", subscriptionId);
            if (!verifyStripe || !snapshot.cancelAtPeriodEnd()) {
                warnWhenRestoreStuck(subscriptionId);
            }
            return Outcome.DEFERRED;
        }

        // 適格を失っている。Stripe へ発行する前に意図を永続化する（Stripe 成功後に DB 確定が失敗しても、
        // 適格に戻った場合に Stripe を揃えられる・確定時の世代照合にも使う）。
        Optional<UUID> intent = txService.prepareIntent(subscriptionId);
        if (intent.isEmpty()) {
            // 対象外になった、または復旧が着手した（MF2(a)）。どちらも発行してはならないので見送り、次回に拾い直す。
            return Outcome.DEFERRED;
        }
        // 冪等キーは<b>試行ごとに新しい</b>（MF1）。Stripe の冪等キーは同じ操作の再送を重複排除して前回の応答を返すだけなので、
        // 固定すると「応答消失のあと Stripe 側が別経路で false に戻された」状態での再送が実際には届かない。
        // true/false の送信はどちらも状態として冪等のため、キーが違っても二重の副作用はない。
        // Stripe へは未予約かどうかによらず発行する。払い手退会由来で予約済みの契約も、復旧の途中で Stripe だけが
        // false になっている可能性があるため、由来を上書きするときに Stripe を確実に true にして揃える（M1(b)）。
        // 既に true への再発行は Stripe 側で変化なし。
        Long periodEndEpoch = null;
        if (snapshot.stripeSubscriptionId() != null) {
            try {
                StripePaymentProvider.SubscriptionInfo info = callStripe(context, () ->
                        stripePaymentProvider.cancelSubscriptionAtPeriodEnd(snapshot.stripeSubscriptionId(),
                                "sub-elig-cancel-" + intent.get() + "-" + UuidV7.generate()));
                periodEndEpoch = info != null ? info.currentPeriodEnd() : null;
            } catch (BusinessException e) {
                if (!isTerminalStripeError(e)) {
                    throw e;
                }
                // Stripe 側にこのサブスクが無い・終端している（SF-E）。true を送れないので DB も予約せず、再試行もしない。
                log.warn(STRIPE_TERMINAL_WARN + " Stripe 側のサブスクが存在しない（または終端済み）ため予約しません"
                        + "（同じ回では再試行しません。状態が続く間は翌日以降も出ます） subscriptionId={}, stripeSub={}",
                        subscriptionId, snapshot.stripeSubscriptionId());
                txService.clearIntent(subscriptionId, intent.get());
                return Outcome.NOT_APPLICABLE;
            }
        } else {
            log.warn("適格喪失の期末解約: stripe_subscription_id 未連結のため DB のみ予約します subscriptionId={}",
                    subscriptionId);
        }

        ApplyOutcome outcome = txService.apply(subscriptionId, snapshot.beneficiaryUserId(), periodEndEpoch,
                intent.get());
        return switch (outcome) {
            case APPLIED -> Outcome.SCHEDULED;
            case RETRY_LATER -> Outcome.DEFERRED;
            default -> Outcome.NOT_APPLICABLE;
        };
    }

    /**
     * 前回の試行が発行の意図を残したまま終わり（Stripe 成功後の DB 確定の失敗など）、いま適格に戻っているとき、
     * Stripe 側の予約を取り消して意図を消す（予告なしの期末解約の防止）。DB が払い手退会由来で予約済みなら
     * Stripe の予約は退会処理のものなので戻さず、意図だけを消す。
     *
     * <p>取り消し（false）の<b>あと</b>に契約を読み直し、DB が予約中（本人の明示解約・別経路の適格喪失・払い手退会の
     * どれでも）になっていたら、新しい冪等キーで true を送り直して補償する（SF1・SF2）。それでも漏れる極狭い窓は、
     * 日次整合バッチの Stripe 実状態との突き合わせが翌日に収束させる。Stripe 側が終端・不在なら取り消しも補償も
     * できないので意図だけを消す（SF-E）。</p>
     */
    private void alignStripeWhenIntentRemains(Snapshot snapshot, EvaluationContext context) {
        UUID intent = snapshot.eligibilityCancelIntentId();
        if (intent == null) {
            return;
        }
        if (!snapshot.cancelAtPeriodEnd() && snapshot.stripeSubscriptionId() != null) {
            try {
                callStripe(context, () -> stripePaymentProvider.revertSubscriptionCancelAtPeriodEnd(
                        snapshot.stripeSubscriptionId(), "sub-elig-revert-" + intent + "-" + UuidV7.generate()));
                log.info("適格喪失の期末解約: 適格に戻ったため Stripe の予約を取り消しました subscriptionId={}",
                        snapshot.id());
                // CMP-261203-2043: 利用者の解約が Stripe へ発行中（意図あり）なら、DB はまだ予約なしでも利用者の true が
                // この false より先に届いていた可能性がある。予約中と同じく true を送り直して利用者の意思を守る。
                boolean reservedMeanwhile = txService.snapshot(snapshot.id())
                        .map(s -> s.cancelAtPeriodEnd() || s.userCancelIntentId() != null).orElse(false);
                if (reservedMeanwhile) {
                    callStripe(context, () -> stripePaymentProvider.cancelSubscriptionAtPeriodEnd(
                            snapshot.stripeSubscriptionId(),
                            "sub-elig-reassert-" + snapshot.id() + "-" + UuidV7.generate()));
                    log.warn("適格喪失の期末解約: 取り消しの間に DB が予約中になったため Stripe へ true を送り直しました "
                            + "subscriptionId={}", snapshot.id());
                }
            } catch (BusinessException e) {
                if (!isTerminalStripeError(e)) {
                    throw e;
                }
                log.warn(STRIPE_TERMINAL_WARN + " Stripe 側のサブスクが存在しない（または終端済み）ため取り消しません"
                        + "（同じ回では再試行しません。状態が続く間は翌日以降も出ます） subscriptionId={}, stripeSub={}",
                        snapshot.id(), snapshot.stripeSubscriptionId());
            }
        }
        txService.clearIntent(snapshot.id(), intent);
    }

    /**
     * DB が予約中なのに Stripe が予約なしのずれを、新しい冪等キーの true で収束させる（日次整合の安全網・MF-A）。
     *
     * <ol>
     *   <li>Stripe の実状態を<b>先に</b>取得する（書き込みもロックも掛けない）。揃っていれば何もしない</li>
     *   <li>予約なしのずれのときだけ、行ロックの下で「DB=予約中・復旧中でない」を再確認して意図を記録する
     *       （{@code prepareResync}）</li>
     *   <li>true を送る</li>
     *   <li>意図を消す（<b>自分で作った意図のときだけ</b>。既存の意図は別の発行が使っている）。この間に払い手退会の
     *       復旧が着手していれば意図は振り直されていて消えず、その痕跡を次回の再判定が見て収束させる</li>
     * </ol>
     *
     * <p>Stripe を読んだあと・意図を記録する前に復旧が確定した場合は、再確認で DB の予約が外れているのを見て送らない。
     * Stripe の状態を取得できない（null）・解約済み（{@code canceled}）なら何もしない。{@code incomplete_expired} と
     * Stripe 側に存在しない（404）は終端のため true を送らず、同じ回では再試行しない（WARN のみ・SF-E）。ここでの失敗は
     * 呼び出し元へ投げない（SF-D・適格の判定を続ける）。</p>
     */
    private void resyncStripeWhenBehind(Snapshot snapshot, EvaluationContext context) {
        if (snapshot.stripeSubscriptionId() == null) {
            return;
        }
        MembershipEligibilityLossTxService.ResyncTicket ticket = null;
        try {
            StripePaymentProvider.SubscriptionDetail detail = callStripe(context, () ->
                    stripePaymentProvider.retrieveSubscriptionDetail(snapshot.stripeSubscriptionId()));
            if (detail == null || "canceled".equals(detail.status()) || detail.cancelAtPeriodEnd()) {
                return;
            }
            if ("incomplete_expired".equals(detail.status())) {
                log.warn(STRIPE_TERMINAL_WARN + " Stripe のサブスクが incomplete_expired（終端）のため突き合わせません"
                        + "（同じ回では再試行しません。状態が続く間は翌日以降も出ます） subscriptionId={}, stripeSub={}",
                        snapshot.id(), snapshot.stripeSubscriptionId());
                return;
            }
            // ずれを見つけた。書き込みとロックはここから（ずれの無い契約には掛けない）。
            Optional<MembershipEligibilityLossTxService.ResyncTicket> prepared = txService.prepareResync(snapshot.id());
            if (prepared.isEmpty()) {
                return;
            }
            ticket = prepared.get();
            callStripe(context, () -> stripePaymentProvider.cancelSubscriptionAtPeriodEnd(
                    snapshot.stripeSubscriptionId(), "sub-elig-resync-" + snapshot.id() + "-" + UuidV7.generate()));
            log.warn("適格喪失の日次整合: DB は期末解約の予約中（由来={}）だが Stripe は予約なしだったため、true を送り直しました "
                    + "subscriptionId={}", snapshot.cancelReason(), snapshot.id());
        } catch (Exception e) {
            if (isTerminalStripeError(e)) {
                log.warn(STRIPE_TERMINAL_WARN + " Stripe 側のサブスクが存在しない（または終端済み）ため突き合わせません"
                        + "（同じ回では再試行しません。状態が続く間は翌日以降も出ます） subscriptionId={}, stripeSub={}",
                        snapshot.id(), snapshot.stripeSubscriptionId());
            } else {
                log.error("適格喪失の日次整合: Stripe の突き合わせに失敗しました（次回に拾い直します） subscriptionId={}",
                        snapshot.id(), e);
            }
        } finally {
            if (ticket != null && ticket.created()) {
                clearIntentQuietly(snapshot.id(), ticket.intentId());
            }
        }
    }

    private void clearIntentQuietly(UUID subscriptionId, UUID intent) {
        try {
            txService.clearIntent(subscriptionId, intent);
        } catch (Exception e) {
            log.error("適格喪失の日次整合: 意図の消去に失敗しました（次回の再判定が拾い直します） subscriptionId={}",
                    subscriptionId, e);
        }
    }

    /** 払い手退会の復旧（RESTORING）が閾値を超えて残っていれば ERROR を出す（取り残しの監視）。 */
    private void warnWhenRestoreStuck(UUID subscriptionId) {
        try {
            txService.findRestoringSince(subscriptionId).ifPresent(since -> {
                Duration elapsed = Duration.between(since, Instant.now(wallClock));
                if (elapsed.compareTo(restoringWarnAfter) > 0) {
                    log.error("適格喪失の期末解約: 払い手退会の復旧（RESTORING）が {} 分続いています（閾値 {} 分）。"
                            + "取り残しの疑い。払い手退会の再試行バッチ・Stripe の状態を確認してください subscriptionId={}",
                            elapsed.toMinutes(), restoringWarnAfter.toMinutes(), subscriptionId);
                }
            });
        } catch (Exception e) {
            log.warn("適格喪失の期末解約: 復旧の経過時間を読めませんでした subscriptionId={}", subscriptionId, e);
        }
    }

    /**
     * Stripe 呼び出しを実行し、成否を文脈へ記録する（日次バッチが連続失敗で打ち切る判断に使う）。
     * 終端・不在の 4xx は障害ではないので失敗として数えない。
     */
    private <T> T callStripe(EvaluationContext context, Supplier<T> call) {
        try {
            T result = call.get();
            context.recordStripeSuccess();
            return result;
        } catch (RuntimeException e) {
            if (!isTerminalStripeError(e)) {
                context.recordStripeFailure();
            }
            throw e;
        }
    }

    /**
     * Stripe 側にサブスクが存在しない・終端している（再試行しても回復しない）エラーか。例外の原因連鎖の
     * {@link StripeException} が 404／410／{@code resource_missing}、または {@code incomplete_expired} を示すもの。
     * 5xx・接続断・429・認証エラー（401/403）は一時的または設定の問題なので終端として扱わない（ERROR で残して再試行する）。
     */
    static boolean isTerminalStripeError(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof StripeException stripe) {
                Integer status = stripe.getStatusCode();
                if (status != null && (status == 404 || status == 410)) {
                    return true;
                }
                if ("resource_missing".equals(stripe.getCode())) {
                    return true;
                }
                String message = stripe.getMessage();
                if (message != null && message.contains("incomplete_expired")) {
                    return true;
                }
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    /**
     * 受益者が今もスコープの適格者か。スコープ自体が失われている（チーム／組織の論理削除・アーカイブ）場合は
     * 所属が残っていても非適格として扱う。所属の判定は購入時と同じ {@link PaymentBeneficiaryEligibilityGate}
     * （「会員のみ」設定はスコープ単位でキャッシュして渡す）。
     */
    private boolean isEligible(Snapshot snapshot, EvaluationContext context) {
        if (!isScopeActive(snapshot.scopeKind(), snapshot.scopeId(), context)) {
            return false;
        }
        Long teamId = snapshot.scopeKind() == ScopeKind.TEAM ? snapshot.scopeId() : null;
        Long organizationId = snapshot.scopeKind() == ScopeKind.ORG ? snapshot.scopeId() : null;
        boolean memberOnly = context.memberOnly.computeIfAbsent(snapshot.scopeKind() + ":" + snapshot.scopeId(),
                key -> beneficiarySettingService.isMemberOnly(teamId, organizationId));
        return eligibilityGate.isBeneficiaryEligible(snapshot.beneficiaryUserId(), teamId, organizationId, memberOnly);
    }

    private boolean isScopeActive(ScopeKind kind, Long scopeId, EvaluationContext context) {
        return context.scopeActive.computeIfAbsent(kind + ":" + scopeId, key -> {
            if (kind == ScopeKind.TEAM) {
                // 論理削除済みは空、アーカイブ済みは archived=true。どちらも会費の対象にならない。
                return teamService.findTeamSummary(scopeId).map(summary -> !summary.archived()).orElse(false);
            }
            // 組織もチームと対称に、論理削除済み（空）・アーカイブ済みを非適格とする（S3）。
            return organizationService.findOrganizationSummary(scopeId).map(summary -> !summary.archived())
                    .orElse(false);
        });
    }
}
