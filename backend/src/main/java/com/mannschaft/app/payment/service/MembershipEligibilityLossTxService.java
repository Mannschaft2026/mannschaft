package com.mannschaft.app.payment.service;

import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.payment.MembershipSubscriptionCancelReason;
import com.mannschaft.app.payment.MembershipSubscriptionStatus;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.entity.MembershipSubscriptionEntity;
import com.mannschaft.app.payment.event.MembershipEligibilityLossNotificationEvent;
import com.mannschaft.app.payment.repository.MembershipSubscriptionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 受益者の適格喪失による期末解約の<b>DB 区間</b>（CMP-261203-1520）。{@link MembershipEligibilityLossRunner} が
 * Stripe 呼び出しをこの区間の外に置くため、別 Bean（プロキシ経由）に分けている。
 *
 * <p>対象行の読み取り（{@link #snapshot}）と確定（{@link #apply}、{@code REQUIRES_NEW}）の 2 つだけを持つ。
 * 確定は {@code findByIdForUpdate} で行ロックを取り、状態・受益者を取り直して再検証する
 * （webhook の終端化・本人の解約・払い手退会の処理と直列化する。{@link MembershipPayerWithdrawalTxService} と同型）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MembershipEligibilityLossTxService {

    /** 期末解約を予約できる状態（PENDING は初回課金前で対象外・終端は対象外）。 */
    static final List<MembershipSubscriptionStatus> TARGET_STATUSES =
            List.of(MembershipSubscriptionStatus.ACTIVE, MembershipSubscriptionStatus.PAST_DUE);

    private final MembershipSubscriptionRepository membershipSubscriptionRepository;
    private final MembershipPayerWithdrawalTxService payerWithdrawalTxService;
    private final ApplicationEventPublisher applicationEventPublisher;

    /**
     * 再判定の対象契約の読み取りビュー。
     *
     * @param id                   契約 ID
     * @param beneficiaryUserId    受益者
     * @param scopeKind            受領主体の種別
     * @param scopeId              受領主体 ID
     * @param cancelAtPeriodEnd    期末解約が予約済みか
     * @param cancelReason         予約の由来（未予約・不明は null）
     * @param stripeSubscriptionId Stripe Subscription ID（未連結なら null）
     */
    public record Snapshot(UUID id, Long beneficiaryUserId, ScopeKind scopeKind, Long scopeId,
                           boolean cancelAtPeriodEnd, MembershipSubscriptionCancelReason cancelReason,
                           String stripeSubscriptionId) {
    }

    /** 確定の結末。 */
    public enum ApplyOutcome {
        /** 期末解約を予約した、または由来を ELIGIBILITY_LOST へ上書きした（通知した）。 */
        APPLIED,
        /** 既に ELIGIBILITY_LOST／本人の明示解約（USER）で、変更なし。 */
        UNCHANGED,
        /** ロック後の再検証で対象外になった（終端化・受益者の変更・消滅）。 */
        NOT_APPLICABLE
    }

    /** 対象（ACTIVE/PAST_DUE・論理削除なし）の契約を読む。対象外なら空。 */
    @Transactional(readOnly = true)
    public Optional<Snapshot> snapshot(UUID subscriptionId) {
        return membershipSubscriptionRepository.findByIdAndDeletedAtIsNull(subscriptionId)
                .filter(s -> TARGET_STATUSES.contains(s.getStatus()))
                .map(s -> new Snapshot(s.getId(), s.getBeneficiaryUserId(), s.getScopeKind(), s.getScopeId(),
                        Boolean.TRUE.equals(s.getCancelAtPeriodEnd()), s.getCancelReason(),
                        s.getStripeSubscriptionId()));
    }

    /**
     * 適格喪失を DB へ確定する（行ロック → 再検証 → 反映 → 払い手退会の作業行の無効化 → 通知の publish）。
     *
     * @param subscriptionId           契約 ID
     * @param expectedBeneficiaryUserId 判定時の受益者（変わっていたら対象外）
     * @param currentPeriodEndEpochSec Stripe が返した期末の unix 秒（Stripe を呼ばなかった／不明なら null）
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ApplyOutcome apply(UUID subscriptionId, Long expectedBeneficiaryUserId, Long currentPeriodEndEpochSec) {
        Optional<MembershipSubscriptionEntity> locked = membershipSubscriptionRepository.findByIdForUpdate(subscriptionId);
        if (locked.isEmpty()) {
            log.info("適格喪失の期末解約: 対象が消滅していました subscriptionId={}", subscriptionId);
            return ApplyOutcome.NOT_APPLICABLE;
        }
        MembershipSubscriptionEntity subscription = locked.get();
        if (!TARGET_STATUSES.contains(subscription.getStatus())
                || !expectedBeneficiaryUserId.equals(subscription.getBeneficiaryUserId())) {
            log.info("適格喪失の期末解約: ロック後の再検証で対象外になりました subscriptionId={}, status={}",
                    subscriptionId, subscription.getStatus());
            return ApplyOutcome.NOT_APPLICABLE;
        }

        boolean wasScheduled = Boolean.TRUE.equals(subscription.getCancelAtPeriodEnd());
        if (!subscription.applyEligibilityLoss()) {
            return ApplyOutcome.UNCHANGED;
        }
        if (!wasScheduled && currentPeriodEndEpochSec != null) {
            LocalDate periodEnd = Instant.ofEpochSecond(currentPeriodEndEpochSec)
                    .atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toLocalDate();
            subscription.applyCurrentPeriod(null, periodEnd);
        }
        // 契約単位の結果をここで確定させる（commit まで遅延させると隣の契約を巻き添えにする）。
        membershipSubscriptionRepository.saveAndFlush(subscription);

        // 払い手退会由来の予約を上書きしたとき、退会取消の復旧対象（作業行）から外す。外さないと、
        // 払い手が退会を取り消した瞬間に「受益者は適格を失っているのに予約が解除される」。
        // 本 tx に参加して作業行を SUPERSEDED にする（外部 API を含まない純粋な DB 更新）。
        payerWithdrawalTxService.supersedeByUserDecision(subscriptionId);

        // 通知は業務 tx 内では publish のみ（配送は AFTER_COMMIT・rollback-only 防止）。
        applicationEventPublisher.publishEvent(new MembershipEligibilityLossNotificationEvent(
                subscription.getId(),
                subscription.getBeneficiaryUserId(),
                subscription.getPayerUserId(),
                subscription.getScopeKind(),
                subscription.getScopeId(),
                subscription.getCurrentPeriodEnd()));
        return ApplyOutcome.APPLIED;
    }
}
