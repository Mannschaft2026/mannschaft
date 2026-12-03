package com.mannschaft.app.payment.service;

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
 *   snapshot（読み取り）→ 適格判定（tx 外）→ Stripe cancel_at_period_end=true（冪等キー固定）→ apply（行ロック・再検証・反映）
 * </pre>
 * <p>Stripe が失敗したら DB は変えない（予約なしのまま）。次回の再判定（イベント・日次バッチ）が拾い直す。
 * Stripe 成功後に DB が失敗しても、同じ冪等キーの再実行は Stripe 側で重複排除され、DB だけが追いつく。</p>
 *
 * <p>例外は外へ投げない（1 件の失敗で他契約の処理を止めない）。失敗は必ず ERROR ログに残す。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MembershipEligibilityLossRunner {

    private final MembershipEligibilityLossTxService txService;
    private final PaymentBeneficiaryEligibilityGate eligibilityGate;
    private final StripePaymentProvider stripePaymentProvider;
    private final TeamService teamService;
    private final OrganizationService organizationService;

    /** 1 件ぶんの処理結果。 */
    public enum Outcome {
        /** 対象外（ACTIVE/PAST_DUE でない・消滅・既に予約済みで変更不要）。 */
        NOT_APPLICABLE,
        /** 受益者は今も適格。何もしない。 */
        ELIGIBLE,
        /** 受益者に GDPR 退会が保留中。即時解約が優先されるため処理しない。 */
        SKIPPED,
        /** 期末解約を予約した（または由来を ELIGIBILITY_LOST へ上書きした）。 */
        SCHEDULED,
        /** 失敗した（次回の再判定が拾い直す）。 */
        FAILED
    }

    /**
     * 1 回の再判定の間だけ有効な文脈。保留中の退会者の集合とスコープの存続状態を使い回し、
     * 契約ごとの問い合わせ（N+1）を避ける。
     */
    public static final class EvaluationContext {
        private final Set<Long> pendingWithdrawalUserIds;
        private final Map<String, Boolean> scopeActive = new HashMap<>();

        public EvaluationContext(Set<Long> pendingWithdrawalUserIds) {
            this.pendingWithdrawalUserIds = pendingWithdrawalUserIds;
        }

        boolean isWithdrawalPending(Long userId) {
            return pendingWithdrawalUserIds.contains(userId);
        }
    }

    /** 契約 1 件を再判定し、適格を失っていれば期末解約を予約する。 */
    public Outcome process(UUID subscriptionId, EvaluationContext context) {
        try {
            return doProcess(subscriptionId, context);
        } catch (Exception e) {
            log.error("適格喪失の期末解約: 処理に失敗しました（次回の再判定が拾い直します） subscriptionId={}",
                    subscriptionId, e);
            return Outcome.FAILED;
        }
    }

    private Outcome doProcess(UUID subscriptionId, EvaluationContext context) {
        Optional<Snapshot> found = txService.snapshot(subscriptionId);
        if (found.isEmpty()) {
            return Outcome.NOT_APPLICABLE;
        }
        Snapshot snapshot = found.get();

        // 本人の明示解約・適格喪失で予約済みなら、判定も Stripe も不要（冪等・Stripe を呼ばない）。
        if (snapshot.cancelAtPeriodEnd()
                && snapshot.cancelReason() != MembershipSubscriptionCancelReason.PAYER_WITHDRAWAL
                && snapshot.cancelReason() != null) {
            return Outcome.NOT_APPLICABLE;
        }
        // 受益者本人の GDPR 退会が保留中なら、退会処理の即時解約が優先される（二重に動かさない）。
        if (context.isWithdrawalPending(snapshot.beneficiaryUserId())) {
            log.info("適格喪失の期末解約: 受益者の退会が保留中のため処理しません subscriptionId={}", subscriptionId);
            return Outcome.SKIPPED;
        }
        if (isEligible(snapshot, context)) {
            return Outcome.ELIGIBLE;
        }

        // 適格を失っている。Stripe へ期末解約を発行する（未予約のときだけ。予約済み＝払い手退会由来は
        // 既に Stripe 側も予約済みなので由来の上書きだけを DB で行う）。
        Long periodEndEpoch = null;
        if (!snapshot.cancelAtPeriodEnd() && snapshot.stripeSubscriptionId() != null) {
            StripePaymentProvider.SubscriptionInfo info = stripePaymentProvider.cancelSubscriptionAtPeriodEnd(
                    snapshot.stripeSubscriptionId(), "sub-elig-cancel-" + subscriptionId);
            periodEndEpoch = info != null ? info.currentPeriodEnd() : null;
        } else if (snapshot.stripeSubscriptionId() == null) {
            log.warn("適格喪失の期末解約: stripe_subscription_id 未連結のため DB のみ予約します subscriptionId={}",
                    subscriptionId);
        }

        ApplyOutcome outcome = txService.apply(subscriptionId, snapshot.beneficiaryUserId(), periodEndEpoch);
        return outcome == ApplyOutcome.APPLIED ? Outcome.SCHEDULED : Outcome.NOT_APPLICABLE;
    }

    /**
     * 受益者が今もスコープの適格者か。スコープ自体が失われている（チーム／組織の論理削除・チームのアーカイブ）場合は
     * 所属が残っていても非適格として扱う。所属の判定は購入時と同じ {@link PaymentBeneficiaryEligibilityGate}。
     */
    private boolean isEligible(Snapshot snapshot, EvaluationContext context) {
        if (!isScopeActive(snapshot.scopeKind(), snapshot.scopeId(), context)) {
            return false;
        }
        Long teamId = snapshot.scopeKind() == ScopeKind.TEAM ? snapshot.scopeId() : null;
        Long organizationId = snapshot.scopeKind() == ScopeKind.ORG ? snapshot.scopeId() : null;
        return eligibilityGate.isBeneficiaryEligible(snapshot.beneficiaryUserId(), teamId, organizationId);
    }

    private boolean isScopeActive(ScopeKind kind, Long scopeId, EvaluationContext context) {
        return context.scopeActive.computeIfAbsent(kind + ":" + scopeId, key -> {
            if (kind == ScopeKind.TEAM) {
                // 論理削除済みは空、アーカイブ済みは archived=true。どちらも会費の対象にならない。
                return teamService.findTeamSummary(scopeId).map(summary -> !summary.archived()).orElse(false);
            }
            return organizationService.isActiveOrganization(scopeId);
        });
    }
}
