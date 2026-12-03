package com.mannschaft.app.payment.service;

import com.mannschaft.app.common.UuidV7;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.payment.MembershipSubscriptionCancelReason;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.service.MembershipEligibilityLossTxService.ApplyOutcome;
import com.mannschaft.app.payment.service.MembershipEligibilityLossTxService.Snapshot;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.team.service.TeamService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 受益者の適格喪失による期末解約を<b>契約 1 件ぶん</b>処理するオーケストレータ（CMP-261203-1520）。
 *
 * <p><b>本クラスに {@code @Transactional} は付けない。</b>適格判定（他ドメインの Repository に届く）と Stripe 呼び出しを
 * トランザクションの外に置き、DB 区間だけを {@link MembershipEligibilityLossTxService}（別 Bean・{@code REQUIRES_NEW}）に
 * 任せる。手順は Stripe 先・DB 後（{@code MembershipSubscriptionService#cancel} と同じ）:</p>
 * <pre>
 *   snapshot（読み取り）→ 適格判定（tx 外）→ 意図の永続化（prepareIntent）→ Stripe cancel_at_period_end=true
 *   （冪等キーは意図の UUID）→ apply（行ロック・再検証・反映・意図の消去）
 * </pre>
 * <p>Stripe が失敗したら DB の予約は変えない（意図だけが残る）。次回の再判定（イベント・日次バッチ）が同じ意図・同じ
 * 冪等キーで拾い直す。Stripe 成功後に DB が失敗しても意図が残るので、同じキーの再実行は Stripe 側で重複排除され
 * DB だけが追いつく。その間に受益者が適格を取り戻した場合は、意図が残っていれば Stripe へ false を発行して揃える
 * （予告なしの期末解約を防ぐ・CMP-261203-1520 S1）。払い手退会の復旧（RESTORING）の最中は触らず次回へ回す（M1）。</p>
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

        public EvaluationContext(Set<Long> pendingWithdrawalUserIds) {
            this.pendingWithdrawalUserIds = pendingWithdrawalUserIds;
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
        // Stripe が false なのが意図した途中状態なので対象外。
        if (verifyStripe && snapshot.cancelAtPeriodEnd() && !snapshot.restoreInProgress()) {
            resyncStripeWhenBehind(snapshot);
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
            alignStripeWhenIntentRemains(snapshot);
            return Outcome.ELIGIBLE;
        }

        // 払い手退会の復旧（Stripe を false にして DB を外す途中）の最中は触らない（M1）。確定側
        // （apply）も行ロックの下で同じ判定を再検証する。
        if (snapshot.restoreInProgress()) {
            log.info("適格喪失の期末解約: 払い手退会の復旧が進行中のため見送ります（次回の再判定が拾い直します） "
                    + "subscriptionId={}", subscriptionId);
            return Outcome.DEFERRED;
        }

        // 適格を失っている。Stripe へ発行する前に意図を永続化する（Stripe 成功後に DB 確定が失敗しても、
        // 適格に戻った場合に Stripe を揃えられる・冪等キーの世代にもなる）。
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
            StripePaymentProvider.SubscriptionInfo info = stripePaymentProvider.cancelSubscriptionAtPeriodEnd(
                    snapshot.stripeSubscriptionId(), "sub-elig-cancel-" + intent.get() + "-" + UuidV7.generate());
            periodEndEpoch = info != null ? info.currentPeriodEnd() : null;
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
     * 日次整合バッチの Stripe 実状態との突き合わせが翌日に収束させる。</p>
     */
    private void alignStripeWhenIntentRemains(Snapshot snapshot) {
        UUID intent = snapshot.eligibilityCancelIntentId();
        if (intent == null) {
            return;
        }
        if (!snapshot.cancelAtPeriodEnd() && snapshot.stripeSubscriptionId() != null) {
            stripePaymentProvider.revertSubscriptionCancelAtPeriodEnd(
                    snapshot.stripeSubscriptionId(), "sub-elig-revert-" + intent + "-" + UuidV7.generate());
            log.info("適格喪失の期末解約: 適格に戻ったため Stripe の予約を取り消しました subscriptionId={}",
                    snapshot.id());
            boolean reservedMeanwhile = txService.snapshot(snapshot.id())
                    .map(Snapshot::cancelAtPeriodEnd).orElse(false);
            if (reservedMeanwhile) {
                stripePaymentProvider.cancelSubscriptionAtPeriodEnd(
                        snapshot.stripeSubscriptionId(), "sub-elig-reassert-" + snapshot.id() + "-" + UuidV7.generate());
                log.warn("適格喪失の期末解約: 取り消しの間に DB が予約中になったため Stripe へ true を送り直しました "
                        + "subscriptionId={}", snapshot.id());
            }
        }
        txService.clearIntent(snapshot.id(), intent);
    }

    /**
     * DB が予約中なのに Stripe が予約なしのずれを、新しい冪等キーの true で収束させる（日次整合の安全網）。
     * Stripe の状態を取得できない（null）・解約済みのときは何もしない。
     */
    private void resyncStripeWhenBehind(Snapshot snapshot) {
        if (snapshot.stripeSubscriptionId() == null) {
            return;
        }
        StripePaymentProvider.SubscriptionDetail detail =
                stripePaymentProvider.retrieveSubscriptionDetail(snapshot.stripeSubscriptionId());
        if (detail == null || "canceled".equals(detail.status()) || detail.cancelAtPeriodEnd()) {
            return;
        }
        stripePaymentProvider.cancelSubscriptionAtPeriodEnd(
                snapshot.stripeSubscriptionId(), "sub-elig-resync-" + snapshot.id() + "-" + UuidV7.generate());
        log.warn("適格喪失の日次整合: DB は期末解約の予約中（由来={}）だが Stripe は予約なしだったため、true を送り直しました "
                + "subscriptionId={}", snapshot.cancelReason(), snapshot.id());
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
