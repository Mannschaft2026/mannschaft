package com.mannschaft.app.payment.service;

import com.mannschaft.app.common.UuidV7;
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
 * <p>対象行の読み取り（{@link #snapshot}）、発行の意図の永続化・消去（{@link #prepareIntent}・{@link #prepareResync}・
 * {@link #clearIntent}）、確定（{@link #apply}）を持つ（書き込みはすべて {@code REQUIRES_NEW}）。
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
     * @param eligibilityCancelIntentId 適格喪失の期末解約を Stripe へ発行する意図（発行前に永続化したもの。無ければ null）
     * @param restoreInProgress    払い手退会の取消による復旧（RESTORING）が進行中か（進行中は上書きしない）
     * @param userCancelIntentId   利用者の期末解約を Stripe へ発行中の意図（CMP-261203-2043。無ければ null）
     */
    public record Snapshot(UUID id, Long beneficiaryUserId, ScopeKind scopeKind, Long scopeId,
                           boolean cancelAtPeriodEnd, MembershipSubscriptionCancelReason cancelReason,
                           String stripeSubscriptionId, UUID eligibilityCancelIntentId,
                           boolean restoreInProgress, UUID userCancelIntentId) {

        /** 利用者解約の意図を持たない読み取りビュー（従来の 9 項目版）。 */
        public Snapshot(UUID id, Long beneficiaryUserId, ScopeKind scopeKind, Long scopeId,
                        boolean cancelAtPeriodEnd, MembershipSubscriptionCancelReason cancelReason,
                        String stripeSubscriptionId, UUID eligibilityCancelIntentId,
                        boolean restoreInProgress) {
            this(id, beneficiaryUserId, scopeKind, scopeId, cancelAtPeriodEnd, cancelReason, stripeSubscriptionId,
                    eligibilityCancelIntentId, restoreInProgress, null);
        }
    }

    /** 確定の結末。 */
    public enum ApplyOutcome {
        /** 期末解約を予約した、または由来を ELIGIBILITY_LOST へ上書きした（通知した）。 */
        APPLIED,
        /** 既に ELIGIBILITY_LOST／本人の明示解約（USER）で、変更なし。 */
        UNCHANGED,
        /** ロック後の再検証で対象外になった（終端化・受益者の変更・消滅）。 */
        NOT_APPLICABLE,
        /**
         * いまは確定できない。払い手退会の復旧（RESTORING）が進行中、または Stripe へ発行していないのに DB が
         * 未予約（復旧で外れた）で、DB だけ予約すると Stripe とずれる。何も変えず、次回の再判定
         * （イベント・日次バッチ）が拾い直す（CMP-261203-1520 M1）。
         */
        RETRY_LATER
    }

    /** 対象（ACTIVE/PAST_DUE・論理削除なし）の契約を読む。対象外なら空。 */
    @Transactional(readOnly = true)
    public Optional<Snapshot> snapshot(UUID subscriptionId) {
        return membershipSubscriptionRepository.findByIdAndDeletedAtIsNull(subscriptionId)
                .filter(s -> TARGET_STATUSES.contains(s.getStatus()))
                .map(s -> new Snapshot(s.getId(), s.getBeneficiaryUserId(), s.getScopeKind(), s.getScopeId(),
                        Boolean.TRUE.equals(s.getCancelAtPeriodEnd()), s.getCancelReason(),
                        s.getStripeSubscriptionId(), s.getEligibilityCancelIntentId(),
                        payerWithdrawalTxService.isRestoreInProgressReadOnly(s.getId()), s.getUserCancelIntentId()));
    }

    /**
     * Stripe へ発行する<b>前</b>に、発行の意図（世代を表す UUID）を永続化する（検分指摘 S1/S2）。
     *
     * <p>既に意図が残っていれば同じ ID を返す（世代を引き継ぐ。Stripe の冪等キーは試行ごとに新しく作るため、
     * 意図は冪等キーではなく「発行中の操作が残っている」印と、確定時の世代照合（{@link #apply}）に使う）。
     * 対象外になっていた、または払い手退会の復旧（{@code RESTORING}）の最中なら空（発行してはならない）。
     * 意図は DB 確定（{@link #apply}）または適格に戻って Stripe を揃えたとき（{@link #clearIntent}）に消える。</p>
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<UUID> prepareIntent(UUID subscriptionId) {
        Optional<MembershipSubscriptionEntity> locked = membershipSubscriptionRepository.findByIdForUpdate(subscriptionId);
        if (locked.isEmpty() || !TARGET_STATUSES.contains(locked.get().getStatus())) {
            return Optional.empty();
        }
        // 【MF2(a)】払い手退会の復旧（RESTORING）の最中は意図を作らない。復旧は Stripe を false にして DB を外す途中で、
        // この窓で Stripe へ true を発行すると、復旧の false と到着順が入れ替わったときにずれが残る。
        // 契約行ロックの下で作業行を読む（行ロック順 subscriptions → cancellations）。
        if (payerWithdrawalTxService.isRestoreInProgress(subscriptionId)) {
            return Optional.empty();
        }
        return Optional.of(ensureIntent(locked.get()));
    }

    /**
     * 突き合わせの意図の記録結果。
     *
     * @param intentId 契約に記録されている意図
     * @param created  この呼び出しが<b>新しく作った</b>意図か。既存の意図（別の発行が使っている）を使い回しただけなら
     *                 {@code false}。呼び出し側が消してよいのは、自分で作ったときだけ
     */
    public record ResyncTicket(UUID intentId, boolean created) {
    }

    /**
     * 日次整合の突き合わせ（Stripe が予約なしなら true を送り直す）で、<b>ずれを見つけたあと</b>に意図を永続化する
     * （再検分 MF-A・4 回目 SF）。
     *
     * <p>突き合わせは「Stripe の状態を読む → true を送る」の間にロックを持たないため、その間に払い手退会の復旧が
     * 着手して Stripe を false・DB を外すと、遅れて届く true が「DB=予約なし・Stripe=予約中」を作りうる。
     * true を送る前に意図を残しておけば、復旧の着手（{@code prepareRestore}）が意図を振り直すため痕跡が残り、次回の
     * 再判定（適格なら Stripe を false へ、非適格なら新しい意図で true を発行し DB も予約する）が収束させる。
     * Stripe を読んだあと・意図を記録する前に復旧が確定していれば、ここで DB の予約が外れているのを見て空を返す
     * （true を送らない）。</p>
     *
     * <p>行ロックの下で「対象で、DB が予約中で、復旧の最中でない」ことを<b>再確認</b>したときだけ意図を返す。
     * ずれの無い契約には呼ばない（書き込みもロックも掛けない）。</p>
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<ResyncTicket> prepareResync(UUID subscriptionId) {
        Optional<MembershipSubscriptionEntity> locked = membershipSubscriptionRepository.findByIdForUpdate(subscriptionId);
        if (locked.isEmpty() || !TARGET_STATUSES.contains(locked.get().getStatus())
                || !Boolean.TRUE.equals(locked.get().getCancelAtPeriodEnd())) {
            return Optional.empty();
        }
        if (payerWithdrawalTxService.isRestoreInProgress(subscriptionId)) {
            return Optional.empty();
        }
        MembershipSubscriptionEntity subscription = locked.get();
        boolean created = subscription.getEligibilityCancelIntentId() == null;
        return Optional.of(new ResyncTicket(ensureIntent(subscription), created));
    }

    private UUID ensureIntent(MembershipSubscriptionEntity subscription) {
        if (subscription.getEligibilityCancelIntentId() == null) {
            subscription.recordEligibilityCancelIntent(UuidV7.generate());
            membershipSubscriptionRepository.saveAndFlush(subscription);
        }
        return subscription.getEligibilityCancelIntentId();
    }

    /**
     * 払い手退会の復旧（{@code RESTORING}）が進行中なら、その作業行を最後に更新した時刻（長く残っていないかの監視用）。
     * 進行中でなければ空。
     */
    @Transactional(readOnly = true)
    public Optional<Instant> findRestoringSince(UUID subscriptionId) {
        return payerWithdrawalTxService.findRestoringSinceReadOnly(subscriptionId);
    }

    /** 意図を消す（適格に戻って Stripe 側の予約を取り消した、または別の由来の予約で不要になった）。指定の意図と一致するときだけ。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void clearIntent(UUID subscriptionId, UUID intentId) {
        membershipSubscriptionRepository.findByIdForUpdate(subscriptionId)
                .filter(s -> intentId != null && intentId.equals(s.getEligibilityCancelIntentId()))
                .ifPresent(s -> {
                    s.clearEligibilityCancelIntent();
                    membershipSubscriptionRepository.saveAndFlush(s);
                });
    }

    /**
     * 適格喪失を DB へ確定する（行ロック → 再検証 → 反映 → 払い手退会の作業行の無効化 → 通知の publish）。
     *
     * @param subscriptionId           契約 ID
     * @param expectedBeneficiaryUserId 判定時の受益者（変わっていたら対象外）
     * @param currentPeriodEndEpochSec Stripe が返した期末の unix 秒（Stripe が返さなかった／不明なら null）
     * @param intentId                 Stripe へ発行したときの意図。契約の現在の意図と一致しなければ確定しない
     *                                 （{@link ApplyOutcome#RETRY_LATER}）。{@code null} は「Stripe へ発行していない」を
     *                                 意味し、DB が未予約なら確定しない
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ApplyOutcome apply(UUID subscriptionId, Long expectedBeneficiaryUserId, Long currentPeriodEndEpochSec,
                              UUID intentId) {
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
        // 【M1】払い手退会の復旧（Stripe を false にして DB を外す途中）の窓に入っていたら、上書きも作業行の無効化も
        // せず再試行に回す。復旧が終われば DB=false になり、次の判定で通常どおり予約される。
        // 同じ理由で、Stripe へ発行していない（intentId=null）のに DB が未予約（復旧で外れた）なら、
        // DB だけを予約すると Stripe とずれるため確定しない。
        // 【MF2(c)】渡された意図が契約の現在の意図と一致しなければ確定しない。復旧の着手（prepareRestore）が意図を
        // 振り直すため、Stripe の true を発行したあとに復旧の false が届いて DB が外れた場合などに、古い世代の
        // 確定が「DB だけ予約中・Stripe は予約なし」を作るのを防ぐ。見送ったあとは次回の再判定（イベント・日次バッチ）が
        // 現在の意図で Stripe へ発行し直して揃える。
        boolean intentMismatch = intentId != null && !intentId.equals(subscription.getEligibilityCancelIntentId());
        // intentId==null は「Stripe へ発行していない」を意味する。本クラスの唯一の呼び出し元（Runner）は常に意図を渡す
        // ため通常は到達しないが、将来の呼び出し元が発行せずに DB だけ予約して Stripe とずれるのを防ぐ防御として残す。
        boolean notIssued = intentId == null && !wasScheduled;
        if (payerWithdrawalTxService.isRestoreInProgress(subscriptionId) || intentMismatch || notIssued) {
            log.info("適格喪失の期末解約: 復旧の進行中・意図の不一致または Stripe 未発行のため確定を見送ります"
                    + "（次回の再判定が拾い直します） subscriptionId={}", subscriptionId);
            return ApplyOutcome.RETRY_LATER;
        }

        boolean changed = subscription.applyEligibilityLoss();
        // 意図は確定（または既に予約済みで不要）の時点で役目を終える。
        if (subscription.getEligibilityCancelIntentId() != null) {
            subscription.clearEligibilityCancelIntent();
        }
        if (!changed) {
            membershipSubscriptionRepository.saveAndFlush(subscription);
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
