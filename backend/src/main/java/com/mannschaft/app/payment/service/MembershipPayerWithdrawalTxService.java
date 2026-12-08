package com.mannschaft.app.payment.service;

import com.mannschaft.app.auth.service.WithdrawalStateQueryService;
import com.mannschaft.app.auth.service.WithdrawalStateQueryService.WithdrawalAttempt;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.payment.MembershipSubscriptionStatus;
import com.mannschaft.app.payment.entity.MembershipPayerWithdrawalCancellationEntity;
import com.mannschaft.app.payment.entity.MembershipPayerWithdrawalCancellationStatus;
import com.mannschaft.app.payment.entity.MembershipSubscriptionEntity;
import com.mannschaft.app.payment.event.MembershipPayerWithdrawalNotificationEvent;
import com.mannschaft.app.payment.repository.MembershipPayerWithdrawalCancellationRepository;
import com.mannschaft.app.payment.repository.MembershipSubscriptionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 柱③-B（CMP-260901-1538）PR-3: 払い手退会に伴う期末解約の<b>トランザクション単位</b>
 * （設計書 {@code billing_payer_handover_design.md} §6.1）。
 *
 * <h2>なぜ Runner と Bean を分けるのか（検分1巡目 P1-2）</h2>
 * <p>1サブスクの処理は「①DB で予約に着手 → ②Stripe 呼び出し（tx 外）→ ③DB へ確定」の3段であり、
 * ①③は<b>それぞれ独立したトランザクション</b>でなければならない。是正前は全件を1つの
 * {@code REQUIRES_NEW} トランザクションで処理しており、<b>最後の flush/commit で1件でも DB 更新が
 * 失敗すると、成功した全契約の DB 変更と通知イベントがまとめてロールバックする</b>一方で、
 * 先に成功した Stripe の {@code cancel_at_period_end=true} は戻らなかった。</p>
 *
 * <p>Spring の {@code @Transactional} はプロキシ経由でしか効かないため、同一クラス内の自己呼び出しでは
 * 新しいトランザクションが始まらない。オーケストレーション（{@link MembershipPayerWithdrawalRunner}）と
 * トランザクション単位（本クラス）を別 Bean に分けるのはこのためである。</p>
 *
 * <h2>行ロックと「今どちらの意思か」の再確認（検分2巡目 P1-1）</h2>
 * <p>各トランザクションは対象行を {@code SELECT ... FOR UPDATE}（{@code findByIdForUpdate}）で
 * ロックしてから状態を<b>取り直して</b>検証する。これが無いと {@code customer.subscription.deleted}
 * webhook（同じ行のロックを取る）と競合し、古い ACTIVE エンティティを保持したままの通常 UPDATE が
 * webhook の CANCELLED を上書きしうる。</p>
 *
 * <p>さらに、退会と退会取消はどちらも共用 {@code event-pool} 上の非同期処理で<b>到達順が保証されない</b>。
 * そこで各トランザクションは、行ロックを保持したまま
 * {@link WithdrawalStateQueryService#findPendingWithdrawalAttempt} で<b>処理時点の真値</b>を引き、
 * 「解約は退会申請中のときだけ」「復旧は退会申請中でないときだけ」進める。同一サブスクに対する両処理は
 * 同じ行ロックで直列化されるため、後から走ったほうは必ず commit 済みの真値を見る。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MembershipPayerWithdrawalTxService {

    /** 期末解約の対象となる状態（{@code PENDING} は初回課金前・終端は対象外）。 */
    private static final List<MembershipSubscriptionStatus> CANCELLABLE_STATUSES =
            List.of(MembershipSubscriptionStatus.ACTIVE, MembershipSubscriptionStatus.PAST_DUE);

    private final MembershipSubscriptionRepository membershipSubscriptionRepository;
    private final MembershipPayerWithdrawalCancellationRepository cancellationRepository;
    private final WithdrawalStateQueryService withdrawalStateQueryService;
    private final ApplicationEventPublisher applicationEventPublisher;

    /**
     * 対象<b>全件</b>の作業行を、Stripe 呼び出しに入る前に一括で {@code PENDING} として永続化する
     * （検分2巡目 P1-2）。
     *
     * <h2>なぜ契約ごとの {@code prepare} だけでは足りないのか</h2>
     * <p>{@code prepare} は各契約の処理が始まって初めて行を作る。したがって「複数契約の途中で
     * プロセスが停止し、まだ {@code prepare} に到達していない契約」には行が残らず、PR-4 の再試行バッチが
     * {@code PENDING/FAILED} を走査しても<b>永久に拾えない</b>。ループに入る前に全件ぶんの行を1つの
     * トランザクションで commit しておけば、この穴は閉じる。</p>
     *
     * <p>それでも「退会本体の commit 後・非同期タスクが始まる前の停止」「{@code event-pool} の投入拒否」
     * では本メソッド自体が呼ばれない。その最後の穴は、作業行ではなく<b>退会状態そのもの</b>を起点にする
     * {@link MembershipSubscriptionService#findWithdrawalCancelBacklog()} が塞ぐ。</p>
     *
     * @return 世代の検証を通り、実際に予約対象として確定した継続課金 ID（退会申請中でなければ空）
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<UUID> reserveAll(Collection<UUID> subscriptionIds, Long payerUserId) {
        Optional<WithdrawalAttempt> attempt =
                withdrawalStateQueryService.lockAndFindPendingWithdrawalAttempt(payerUserId);
        if (attempt.isEmpty()) {
            // 退会取消が先に確定している。古い退会イベントで解約を作ってはならない。
            log.info("払い手退会に伴う期末解約: 処理時点で退会申請中ではないため中止します payerUserId={}", payerUserId);
            return List.of();
        }
        UUID withdrawalAttemptId = attempt.get().attemptId();
        Instant withdrawalAttemptAt = attempt.get().requestedAt();

        List<UUID> reserved = new java.util.ArrayList<>();
        for (UUID subscriptionId : subscriptionIds) {
            MembershipPayerWithdrawalCancellationEntity record =
                    cancellationRepository.findBySubscriptionIdForUpdate(subscriptionId)
                            .orElseGet(() -> MembershipPayerWithdrawalCancellationEntity.builder()
                                    .subscriptionId(subscriptionId)
                                    .payerUserId(payerUserId)
                                    .attemptCount(0)
                                    .withdrawalAttemptId(withdrawalAttemptId)
                                    .withdrawalAttemptAt(withdrawalAttemptAt)
                                    .status(MembershipPayerWithdrawalCancellationStatus.PENDING)
                                    .build());
            // 同じ退会試行で既に確定済み（イベント再送）。行を PENDING へ差し戻さない。
            // 同一性は【退会試行の識別子】で判定する（時刻は秒精度で同一秒内の再退会を区別できない）。
            if (sameAttempt(record, withdrawalAttemptId)
                    && record.getStatus() == MembershipPayerWithdrawalCancellationStatus.SUCCEEDED) {
                continue;
            }
            record.setPayerUserId(payerUserId);
            // 冪等トークンは退会試行が変わったときだけ払い直す（同一試行の再送では固定）。
            record.reserveForGeneration(withdrawalAttemptId, withdrawalAttemptAt);
            cancellationRepository.saveAndFlush(record);
            reserved.add(subscriptionId);
        }
        log.info("払い手退会に伴う期末解約: 作業行を先行永続化しました payerUserId={}, 世代={}, 件数={}",
                payerUserId, withdrawalAttemptAt, reserved.size());
        return List.copyOf(reserved);
    }

    /**
     * 1件ぶんの予約着手（tx①）。行ロック後に「今も退会申請中か」と契約状態を再検証する。
     *
     * @return Stripe へ発行すべき対象（{@link PreparedTarget}）。処理不要なら空
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<PreparedTarget> prepare(UUID subscriptionId, Long payerUserId) {
        // 【ロック順序】users → membership_subscriptions → membership_payer_withdrawal_cancellations。
        // 全経路でこの順を守る（検分4巡目 P2 のデッドロック指摘）。ユーザー行をロックして読むことで、
        // 真値の確認と本トランザクションの書き込みが線形化する（同 P1-3）。
        Optional<WithdrawalAttempt> attempt =
                withdrawalStateQueryService.lockAndFindPendingWithdrawalAttempt(payerUserId);
        if (attempt.isEmpty()) {
            log.info("払い手退会に伴う期末解約: 処理時点で退会申請中ではないためスキップ subscriptionId={}", subscriptionId);
            return Optional.empty();
        }
        UUID currentAttemptId = attempt.get().attemptId();

        Optional<MembershipSubscriptionEntity> locked =
                membershipSubscriptionRepository.findByIdForUpdate(subscriptionId);
        if (locked.isEmpty()) {
            log.info("払い手退会に伴う期末解約: 対象が消滅していました subscriptionId={}", subscriptionId);
            return Optional.empty();
        }
        MembershipSubscriptionEntity subscription = locked.get();

        // 抽出時点から状態が変わっている可能性がある（webhook・本人操作）。ロック後に取り直して判断する。
        if (!payerUserId.equals(subscription.getPayerUserId())
                || !CANCELLABLE_STATUSES.contains(subscription.getStatus())) {
            log.info("払い手退会に伴う期末解約: ロック後の再検証で対象外になりました subscriptionId={}, status={}",
                    subscriptionId, subscription.getStatus());
            return Optional.empty();
        }
        MembershipPayerWithdrawalCancellationEntity record =
                cancellationRepository.findBySubscriptionIdForUpdate(subscriptionId)
                        .orElseGet(() -> MembershipPayerWithdrawalCancellationEntity.builder()
                                .subscriptionId(subscriptionId)
                                .payerUserId(payerUserId)
                                .attemptCount(0)
                                .withdrawalAttemptId(currentAttemptId)
                                .withdrawalAttemptAt(attempt.get().requestedAt())
                                .status(MembershipPayerWithdrawalCancellationStatus.PENDING)
                                .build());

        // 【要】「既に cancel_at_period_end=true だからスキップ」を DB の列だけで判断してはならない
        // （Codex 検分5巡目 P1-2）。次の経路で Stripe と DB が乖離した状態が作れる:
        //   ①世代Aの復旧で Stripe の予約解除が成功 → ②applyRestore の前に世代Bの再退会が commit →
        //   ③applyRestore が再退会を検出して DB の true を残したまま false を返す →
        //   ④世代Bの reserveAll が作業行を PENDING にする → ⑤ここで DB の true だけを見てスキップ。
        // 結果「Stripe=false・DB=true・作業行=PENDING」で、世代Bの解約が永久に発行されない。
        // 作業行が【非終端】＝自分たちの処理が途中である間は、DB が true でも Stripe へ発行して揃える。
        boolean workInFlight = record.getId() != null
                && MembershipPayerWithdrawalCancellationStatus.NON_TERMINAL.contains(record.getStatus());
        if (Boolean.TRUE.equals(subscription.getCancelAtPeriodEnd()) && workInFlight
                && isForeignReservation(subscription)) {
            // 作業の途中で、本人の明示解約・受益者の適格喪失が先に予約を確定させた（CMP-261203-1520 M2）。
            // その予約は退会取消で解除してはならないため、作業行を無効化して終える（Stripe も呼ばない）。
            terminateAsSuperseded(record, "別の由来（" + subscription.getCancelReason() + "）で期末解約が予約済みです");
            return Optional.empty();
        }
        if (Boolean.TRUE.equals(subscription.getCancelAtPeriodEnd()) && !workInFlight) {
            // 本人の明示解約など、自分たち以外が予約したもの。触らない。
            log.info("払い手退会に伴う期末解約: 既に予約済み（自分たちの処理ではない）のためスキップ subscriptionId={}",
                    subscriptionId);
            return Optional.empty();
        }

        // 退会 → 取消 → 再退会で払い手が同じ行を再利用する。payer と世代は毎回上書きする。
        record.setPayerUserId(payerUserId);
        record.markAttempt(currentAttemptId, attempt.get().requestedAt(),
                subscription.getStripeSubscriptionId());
        cancellationRepository.saveAndFlush(record);

        return Optional.of(new PreparedTarget(subscriptionId, subscription.getStripeSubscriptionId(),
                currentAttemptId, record.getWithdrawalAttemptToken()));
    }

    /**
     * 1件ぶんの確定（tx③）。Stripe 成功後に行ロックを取り直して DB へ反映し、{@code SUCCEEDED} を記録する。
     *
     * @param currentPeriodEndEpochSec Stripe が返した期末 unix 秒（不明なら null）
     * @return DB へ期末解約を反映したら true（既に終端・既に予約済みなら false）
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ApplyOutcome applyScheduled(UUID subscriptionId, Long payerUserId,
            UUID withdrawalAttemptId, Long currentPeriodEndEpochSec) {

        // 【要】ここでも世代を再検証する（Codex 検分3巡目 P1-2）。
        // tx① で真値を確かめてもロックはそこで解放され、Stripe 呼び出しの間に退会が取り消されうる。
        // 再検証が無いと「退会取消済みなのに期末解約され、作業行は終端 SUCCEEDED」という、
        // backlog にも再試行にも載らない回復不能な状態が作れてしまう。
        // ロック順序は users → subscriptions → cancellations（検分4巡目 P2）。
        Optional<WithdrawalAttempt> current =
                withdrawalStateQueryService.lockAndFindPendingWithdrawalAttempt(payerUserId);

        MembershipSubscriptionEntity subscription = membershipSubscriptionRepository
                .findByIdForUpdate(subscriptionId)
                .orElseThrow(() -> new IllegalStateException(
                        "期末解約の確定対象が見つかりません subscriptionId=" + subscriptionId));

        if (!payerUserId.equals(subscription.getPayerUserId())) {
            throw new IllegalStateException(
                    "期末解約の確定対象の payer が変わっています subscriptionId=" + subscriptionId);
        }

        // 作業行は【自分の退会試行のものであるときだけ】更新する。この規則を分岐ごとに漏らさない。
        Optional<MembershipPayerWithdrawalCancellationEntity> recordOpt =
                cancellationRepository.findBySubscriptionIdForUpdate(subscriptionId);
        boolean recordIsOurs = recordOpt.isPresent() && sameAttempt(recordOpt.get(), withdrawalAttemptId);

        if (current.isEmpty() || !java.util.Objects.equals(current.get().attemptId(), withdrawalAttemptId)) {
            log.warn("払い手退会に伴う期末解約: Stripe 呼び出しの間に退会状態が変わったため DB へ反映しません "
                            + "subscriptionId={}, 着手時の退会試行={}, 現在={}",
                    subscriptionId, withdrawalAttemptId,
                    current.map(WithdrawalAttempt::attemptId).orElse(null));
            if (recordIsOurs) {
                // Stripe 側には既に cancel_at_period_end=true が入っている可能性がある。
                // RESTORING（＝取り消す必要がある）として非終端で残し、復旧経路に拾わせる。
                recordOpt.get().markRestoring();
                cancellationRepository.saveAndFlush(recordOpt.get());
            } else {
                // 【要】作業行が既に別の退会試行のものになっている場合は触らない（単点確認3回目 P1）。
                // 是正前はここを無条件に RESTORING へ上書きしており、
                // 「Bが SUCCEEDED まで完了した行を、遅れて届いたAが非終端へ戻す」ことができた。
                // その直後の prepareRestore は「現在Bの退会中」でスキップするため、
                // Bの行が誤った非終端状態のまま残り続けた。
                log.warn("払い手退会に伴う期末解約: 作業行は既に別の退会試行のものなので変更しません "
                        + "subscriptionId={}, 着手時の退会試行={}", subscriptionId, withdrawalAttemptId);
            }
            return ApplyOutcome.ABORTED_GENERATION_CHANGED;
        }

        boolean applied = false;
        if (CANCELLABLE_STATUSES.contains(subscription.getStatus())
                && !Boolean.TRUE.equals(subscription.getCancelAtPeriodEnd())) {
            subscription.scheduleCancelAtPeriodEnd(com.mannschaft.app.payment.MembershipSubscriptionCancelReason.PAYER_WITHDRAWAL);
            if (currentPeriodEndEpochSec != null) {
                LocalDate periodEnd = Instant.ofEpochSecond(currentPeriodEndEpochSec)
                        .atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toLocalDate();
                subscription.applyCurrentPeriod(null, periodEnd);
            }
            // 契約単位の DB 結果をここで確定させる（commit まで遅延させると隣の契約を巻き添えにする）。
            membershipSubscriptionRepository.saveAndFlush(subscription);
            applied = true;
        } else {
            // webhook が先に終端化した／既に誰かが期末解約を予約していた。
            // 【重要】この場合を SUCCEEDED にしてはならない（Codex 検分3巡目 P1-3）。
            // 「既に cancel_at_period_end=true」は本人の明示解約かもしれず、SUCCEEDED にすると
            // 退会取消の復旧処理が【本人の意思】を退会由来と誤認して解除してしまう。
            log.info("払い手退会に伴う期末解約: 確定時点で自分が反映すべき状態ではないため DB 更新を行いません "
                    + "subscriptionId={}, status={}, cancelAtPeriodEnd={}",
                    subscriptionId, subscription.getStatus(), subscription.getCancelAtPeriodEnd());
        }

        final boolean scheduledByUs = applied;
        // ここでも「自分の退会試行の作業行」のときだけ更新する（他試行の行は一切触らない）。
        if (recordIsOurs) {
            MembershipPayerWithdrawalCancellationEntity record = recordOpt.get();
            MembershipPayerWithdrawalCancellationStatus recordStatus = record.getStatus();
            // ★【同一世代の後行処理が来歴を壊さない】（PR-4 Codex検分1巡目 P1-2）
            //   元イベントと夜次再試行バッチは、同じ PENDING 行に対してそれぞれ prepare を通過できる
            //   （行ロックは各短期トランザクションの中でしか保持されず、Stripe 呼び出しを跨げない）。
            //   先行が SUCCEEDED まで確定させたあと、後行がここへ来ると
            //   「DB は既に cancel_at_period_end=true・作業行は SUCCEEDED」に見えるため、
            //   是正前は ours=false と判定して SUPERSEDED へ落としていた。
            //   SUPERSEDED は復旧対象外であり、【退会由来という来歴が失われて】
            //   後日の退会取消で期末解約が解除されなくなる（利用者の意思に反する終了）。
            //   recordIsOurs は「この行が自分と同一の退会試行のものである」ことを
            //   users.withdrawal_attempt_id 由来の正本で確認済みなので、
            //   同一世代の SUCCEEDED は【冪等な成功】として維持するのが正しい。
            if (recordStatus == MembershipPayerWithdrawalCancellationStatus.SUCCEEDED) {
                log.info("払い手退会に伴う期末解約: 同一の退会試行で既に確定済みのため冪等成功として維持します "
                        + "subscriptionId={}, 退会試行={}", subscriptionId, withdrawalAttemptId);
            } else if (recordStatus == MembershipPayerWithdrawalCancellationStatus.RESTORING) {
                // 解除に着手済みの行を解約側が上書きしてはならない（処理の向きが逆）。
                log.warn("払い手退会に伴う期末解約: 解除処理が進行中の作業行のため状態を変更しません "
                        + "subscriptionId={}, 退会試行={}", subscriptionId, withdrawalAttemptId);
            } else if (!scheduledByUs && Boolean.TRUE.equals(subscription.getCancelAtPeriodEnd())
                    && isForeignReservation(subscription)) {
                // 既に予約されているが、それは退会処理由来ではない（本人の明示解約・受益者の適格喪失・不明）。
                // SUCCEEDED にすると退会取消の復旧がその予約を解除してしまう（CMP-261203-1520 M2）。
                record.markSuperseded();
            } else if (scheduledByUs
                    || recordStatus == MembershipPayerWithdrawalCancellationStatus.PENDING) {
                // DB 列が既に true でも、それを立てたのが自分たちなら SUCCEEDED が正しい
                // （検分5巡目 P1-2 の経路では DB=true のまま Stripe へ発行し直している）。
                record.markSucceeded(Instant.now());
            } else {
                // 自分が予約したのではない＝復旧の対象にしてはいけない（検分3巡目 P1-3）。
                record.markSuperseded();
            }
            cancellationRepository.saveAndFlush(record);
        }

        if (applied) {
            // 通知は業務 tx 内では publish のみ（配送は AFTER_COMMIT・rollback-only 防止）。
            applicationEventPublisher.publishEvent(new MembershipPayerWithdrawalNotificationEvent(
                    subscription.getId(),
                    subscription.getBeneficiaryUserId(),
                    subscription.getScopeKind(),
                    subscription.getScopeId(),
                    subscription.getCurrentPeriodEnd(),
                    payerUserId));
        }
        return applied ? ApplyOutcome.APPLIED : ApplyOutcome.SKIPPED;
    }

    /**
     * 失敗を永続化する（再試行対象として残す・tx③'）。
     *
     * <p>ログだけで済ませないのがこのメソッドの唯一の存在理由である。行が残っていなければ
     * PR-4 の再試行バッチは対象を拾いようがない。</p>
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markFailed(UUID subscriptionId, UUID withdrawalAttemptId, String error) {
        cancellationRepository.findBySubscriptionIdForUpdate(subscriptionId)
                // 【要】自分の世代・自分が着手した行だけを FAILED にする（Codex 検分4巡目 P1-2）。
                // 無条件に倒すと、本人の明示解約で SUPERSEDED になった行や別世代の SUCCEEDED 行まで
                // FAILED へ戻り、広げた復旧対象集合によって【本人の明示解約が解除され得る】。
                .filter(record -> sameAttempt(record, withdrawalAttemptId))
                .filter(record -> record.getStatus() == MembershipPayerWithdrawalCancellationStatus.PENDING)
                .ifPresent(record -> {
                    record.markFailed(error);
                    cancellationRepository.saveAndFlush(record);
                });
    }

    /**
     * 退会取消による復旧の着手（tx①・検分1巡目 P1-3／2巡目 P1-1・P1-3）。
     *
     * <p>行ロックを取ったうえで次の3つを確かめ、すべて満たすときだけ Stripe へ進む。</p>
     * <ol>
     *   <li><b>いま退会申請中ではないこと</b>——再退会が始まっているのに古い取消イベントで
     *       解約を解除してはならない</li>
     *   <li>この行が<b>退会処理由来</b>であり、{@code SUPERSEDED}（本人の新しい意思で上書き済み）でないこと</li>
     *   <li>サブスクが実際に期末解約予約のままであること</li>
     * </ol>
     *
     * <p><b>Stripe 呼び出しの前に {@code RESTORING} を commit する</b>のが要点である。これが無いと
     * 「Stripe 解除成功・DB 反映前に停止」で {@code SUCCEEDED} のまま残り、再試行対象（非終端）にも
     * 入らず、取消イベントも再配送されないため永久に不整合が残る（検分2巡目 P1-3）。</p>
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<PreparedTarget> prepareRestore(UUID subscriptionId, Long payerUserId) {
        // 【ロック順序】users → membership_subscriptions → membership_payer_withdrawal_cancellations
        // （検分4巡目 P2）。是正前は cancellations を先に取っており、applyScheduled と逆順で
        // デッドロックしうる並びだった。
        // 再退会が始まっていたら復旧しない（イベントの到達順に依存しない・検分2巡目 P1-1）。
        if (withdrawalStateQueryService.lockAndFindPendingWithdrawalAttempt(payerUserId).isPresent()) {
            log.info("払い手退会取消: 処理時点で再び退会申請中のため復旧しません subscriptionId={}", subscriptionId);
            return Optional.empty();
        }

        Optional<MembershipSubscriptionEntity> locked =
                membershipSubscriptionRepository.findByIdForUpdate(subscriptionId);

        Optional<MembershipPayerWithdrawalCancellationEntity> recordOpt =
                cancellationRepository.findBySubscriptionIdForUpdate(subscriptionId);
        if (recordOpt.isEmpty()
                || !recordOpt.get().isRestorable()
                || !payerUserId.equals(recordOpt.get().getPayerUserId())) {
            return Optional.empty();
        }

        MembershipPayerWithdrawalCancellationEntity record = recordOpt.get();
        if (locked.isEmpty()) {
            // 対象が消えた。非終端のまま残すと照合バッチが永久に拾い続ける（検分3巡目 P2）。
            terminateAsSuperseded(record, "対象の継続課金が存在しません");
            return Optional.empty();
        }
        MembershipSubscriptionEntity subscription = locked.get();
        if (!payerUserId.equals(subscription.getPayerUserId())
                || !CANCELLABLE_STATUSES.contains(subscription.getStatus())) {
            // payer が変わった／期末が到来して終端化した。もう戻せないので非終端から降ろす。
            terminateAsSuperseded(record,
                    "復旧できない状態です（status=" + subscription.getStatus() + "）");
            return Optional.empty();
        }

        // DB が期末解約のままかどうかで扱いを分ける。
        // - SUCCEEDED: 自分が予約した確証がある。予約が外れていれば本人が別の判断をしたということ。
        // - PENDING/RESTORING: Stripe 側の状態が不明（tx② に到達しなかった窓）。DB が false でも
        //   Stripe には予約が入っている可能性があるため、必ず Stripe の取り消しまで進める。
        boolean dbScheduled = Boolean.TRUE.equals(subscription.getCancelAtPeriodEnd());
        if (record.getStatus() == MembershipPayerWithdrawalCancellationStatus.SUCCEEDED && !dbScheduled) {
            terminateAsSuperseded(record, "本人の操作で期末解約の予約が既に解除されています");
            return Optional.empty();
        }
        if (dbScheduled && isForeignReservation(subscription)) {
            // 予約の由来が退会処理ではない（本人の明示解約・受益者の適格喪失）。退会取消で解除してはならない
            // （CMP-261203-1520 M2）。Stripe にも触れない。
            terminateAsSuperseded(record, "期末解約の由来が退会処理ではありません（"
                    + subscription.getCancelReason() + "）");
            return Optional.empty();
        }
        if (!dbScheduled && subscription.getStripeSubscriptionId() == null) {
            // Stripe 未連結かつ DB も予約なし＝取り消すものが何も無い。
            terminateAsSuperseded(record, "取り消すべき予約がありません");
            return Optional.empty();
        }

        // ここは識別子で絞らなくてよい。直前にユーザー行をロックして「退会申請中でない」ことを
        // 確かめており、新しい退会試行は退会申請なしには生まれない（＝並行世代が存在しえない）。
        // 逆に applyScheduled は Stripe を跨いでロックが切れるため、そちらは識別子で絞る必要がある。
        record.markRestoring();
        cancellationRepository.saveAndFlush(record);

        // 【MF2(b)】適格喪失の期末解約が Stripe へ発行中（意図が残っている）なら、意図を消さずに新しく振り直す。
        // 復旧は Stripe を false にして DB を外す。適格喪失側の確定は渡された意図が契約の現在の意図と一致するときだけ
        // 通るため、振り直しで「true のあとに復旧の false が届いたのに、古い世代の確定が DB を予約中にする」窓を塞ぐ。
        // 振り直しの後は次回の再判定が新しい意図で Stripe へ発行し直す。
        // CMP-261203-2043: 利用者解約の意図も同じ理由で振り直す。解約 API の tx2 は渡された意図が現在の意図と一致する
        // ときだけ確定するため、「利用者の true のあとに復旧の false が届いたのに、古い世代の tx2 が DB を予約中にする」
        // 窓を塞げる（tx2 は確定せず 5xx を返し、利用者の再試行が新しい意図＝新しい冪等キーで Stripe へ発行し直す）。
        boolean rotated = false;
        if (subscription.getEligibilityCancelIntentId() != null) {
            subscription.recordEligibilityCancelIntent(com.mannschaft.app.common.UuidV7.generate());
            rotated = true;
        }
        if (subscription.getUserCancelIntentId() != null) {
            subscription.recordUserCancelIntent(com.mannschaft.app.common.UuidV7.generate());
            rotated = true;
        }
        if (rotated) {
            membershipSubscriptionRepository.saveAndFlush(subscription);
        }

        return Optional.of(new PreparedTarget(subscriptionId, subscription.getStripeSubscriptionId(),
                record.getWithdrawalAttemptId(), record.getWithdrawalAttemptToken()));
    }

    /** 非終端のまま照合バッチに拾われ続けないよう、復旧不能な行を終端化する（検分3巡目 P2）。 */
    private void terminateAsSuperseded(MembershipPayerWithdrawalCancellationEntity record, String reason) {
        log.info("払い手退会取消: 復旧対象外のため作業行を終端化します subscriptionId={}, 理由={}",
                record.getSubscriptionId(), reason);
        record.markSuperseded();
        record.setLastError(reason);
        cancellationRepository.saveAndFlush(record);
    }

    /**
     * 退会取消による復旧の確定（tx③・P1-3）。{@code cancel_at_period_end} を解除し、復旧済みとして記録する。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean applyRestore(UUID subscriptionId, Long payerUserId, UUID withdrawalAttemptId) {
        // 【要】復旧側でも世代と真値を再検証する（Codex 検分4巡目 P1-2）。
        // 是正前は subscriptionId と payerUserId しか見ておらず、
        // 「世代Aの復旧が Stripe を呼んでいる間に世代Bの再退会が完了」した場合、
        // 遅れて戻った世代Aが【世代Bの解約予約を解除】できてしまった。
        // ロック順序は users → subscriptions → cancellations。
        if (withdrawalStateQueryService.lockAndFindPendingWithdrawalAttempt(payerUserId).isPresent()) {
            log.warn("払い手退会取消: 復旧の確定時点で再び退会申請中のため DB を戻しません subscriptionId={}",
                    subscriptionId);
            return false;
        }

        MembershipSubscriptionEntity subscription = membershipSubscriptionRepository
                .findByIdForUpdate(subscriptionId)
                .orElseThrow(() -> new IllegalStateException(
                        "復旧対象が見つかりません subscriptionId=" + subscriptionId));

        Optional<MembershipPayerWithdrawalCancellationEntity> recordOpt =
                cancellationRepository.findBySubscriptionIdForUpdate(subscriptionId);
        if (recordOpt.isEmpty()
                || recordOpt.get().getStatus() != MembershipPayerWithdrawalCancellationStatus.RESTORING
                || !sameAttempt(recordOpt.get(), withdrawalAttemptId)) {
            // 自分が着手した復旧ではない（別世代・本人操作で SUPERSEDED 化・既に確定済み）。
            log.info("払い手退会取消: 作業行が自分の復旧ではないため DB を戻しません subscriptionId={}, 退会試行={}",
                    subscriptionId, withdrawalAttemptId);
            return false;
        }

        boolean applied = false;
        MembershipPayerWithdrawalCancellationEntity record = recordOpt.get();
        if (payerUserId.equals(subscription.getPayerUserId())
                && CANCELLABLE_STATUSES.contains(subscription.getStatus())
                && Boolean.TRUE.equals(subscription.getCancelAtPeriodEnd())
                && isForeignReservation(subscription)) {
            // 予約の由来が退会処理ではない（CMP-261203-1520 M2）。解除せず、作業行を無効化して終える。
            log.warn("払い手退会取消: 期末解約の由来が退会処理ではないため DB を戻しません subscriptionId={}, 由来={}",
                    subscriptionId, subscription.getCancelReason());
            record.markSuperseded();
            record.setLastError("期末解約の由来が退会処理ではありません（" + subscription.getCancelReason() + "）");
            cancellationRepository.saveAndFlush(record);
            return false;
        }
        if (payerUserId.equals(subscription.getPayerUserId())
                && CANCELLABLE_STATUSES.contains(subscription.getStatus())
                && Boolean.TRUE.equals(subscription.getCancelAtPeriodEnd())) {
            subscription.clearCancelAtPeriodEnd();
            membershipSubscriptionRepository.saveAndFlush(subscription);
            applied = true;
        }

        record.markRestored(Instant.now());
        cancellationRepository.saveAndFlush(record);
        return applied;
    }

    /**
     * 予約の由来が退会処理（{@code PAYER_WITHDRAWAL}）<b>ではない</b>か（本人の明示解約・受益者の適格喪失・不明）。
     * 退会取消の復旧は、由来が {@code PAYER_WITHDRAWAL} の予約だけを解除する（CMP-261203-1520 M2）。
     */
    private static boolean isForeignReservation(MembershipSubscriptionEntity subscription) {
        return subscription.getCancelReason()
                != com.mannschaft.app.payment.MembershipSubscriptionCancelReason.PAYER_WITHDRAWAL;
    }

    /**
     * この契約の退会取消による復旧（{@code RESTORING}）が進行中か（CMP-261203-1520 M1）。
     *
     * <p>復旧は「Stripe の予約を外す → DB の予約を外す」の 2 段で、間に Stripe は false・DB は true の窓がある。
     * 適格喪失の確定がその窓に入ると、由来の上書きで作業行が無効化され、復旧の DB 解除だけが空振りして
     * 「DB は予約中・Stripe は予約なし」のずれが永続する。確定側はこの窓を見たら何も変えず再試行に回す。
     * 呼び出し元の契約行ロックの下で呼ぶこと（行ロック順 subscriptions → cancellations）。</p>
     */
    @Transactional
    public boolean isRestoreInProgress(UUID subscriptionId) {
        return cancellationRepository.findBySubscriptionIdForUpdate(subscriptionId)
                .map(record -> record.getStatus() == MembershipPayerWithdrawalCancellationStatus.RESTORING)
                .orElse(false);
    }

    /**
     * 復旧の確定（{@link #applyRestore}）が DB を戻さなかったあと、Stripe は既に false にされているのに DB は
     * 退会処理以外の由来（本人の明示解約・適格喪失）で予約中のままか、を調べる（再検分 SF4）。該当すれば
     * Stripe Subscription ID を返す。呼び出し側はそれへ {@code cancel_at_period_end=true} を送り直して揃える。
     */
    @Transactional(readOnly = true)
    public Optional<String> findStripeIdToReassertAfterRestore(UUID subscriptionId) {
        return membershipSubscriptionRepository.findByIdAndDeletedAtIsNull(subscriptionId)
                .filter(s -> CANCELLABLE_STATUSES.contains(s.getStatus()))
                .filter(s -> Boolean.TRUE.equals(s.getCancelAtPeriodEnd()) && isForeignReservation(s))
                .map(MembershipSubscriptionEntity::getStripeSubscriptionId);
    }

    /**
     * 復旧（{@code RESTORING}）が進行中なら、その作業行を最後に更新した時刻を返す（長く残っていないかの監視用・読み取りのみ）。
     * 復旧が進行中でなければ空。
     */
    @Transactional(readOnly = true)
    public Optional<Instant> findRestoringSinceReadOnly(UUID subscriptionId) {
        return cancellationRepository.findBySubscriptionId(subscriptionId)
                .filter(record -> record.getStatus() == MembershipPayerWithdrawalCancellationStatus.RESTORING)
                .map(MembershipPayerWithdrawalCancellationEntity::getUpdatedAt);
    }

    /** {@link #isRestoreInProgress} のロックなし版（判定前の読み取り用。確定側は必ずロック版で再検証する）。 */
    @Transactional(readOnly = true)
    public boolean isRestoreInProgressReadOnly(UUID subscriptionId) {
        return cancellationRepository.findBySubscriptionId(subscriptionId)
                .map(record -> record.getStatus() == MembershipPayerWithdrawalCancellationStatus.RESTORING)
                .orElse(false);
    }

    /**
     * 作業行が指定の<b>退会試行</b>に属するか。
     *
     * <p>同一性の根拠は {@code users.withdrawal_attempt_id}（退会申請のたびに新規採番される正本）
     * だけである。時刻（秒精度）や作業行の状態から推測してはならない。</p>
     */
    private boolean sameAttempt(MembershipPayerWithdrawalCancellationEntity record,
            UUID withdrawalAttemptId) {
        return withdrawalAttemptId != null
                && withdrawalAttemptId.equals(record.getWithdrawalAttemptId());
    }

    /**
     * 復旧の失敗を永続化する（{@code RESTORING} のまま残し、{@code last_error} に理由を刻む）。
     *
     * <p>{@code FAILED} へは倒さない。{@code FAILED} は「解約が未了」を意味し、再試行バッチの扱いが
     * 逆向きになるためである。{@code RESTORING} のままなら「解除の途中」という正しい意味で拾える。</p>
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markRestoreFailed(UUID subscriptionId, UUID withdrawalAttemptId, String error) {
        cancellationRepository.findBySubscriptionIdForUpdate(subscriptionId)
                // 同上。自分が RESTORING にした行だけへ理由を刻む（別世代・SUPERSEDED を巻き戻さない）。
                .filter(record -> sameAttempt(record, withdrawalAttemptId))
                .filter(record -> record.getStatus() == MembershipPayerWithdrawalCancellationStatus.RESTORING)
                .ifPresent(record -> {
                    record.setLastError(error != null && error.length() > 1000
                            ? error.substring(0, 1000) : error);
                    cancellationRepository.saveAndFlush(record);
                });
    }

    /**
     * 本人の明示的な操作により、この行が示す「退会処理由来」という由来を無効化する
     * （{@code SUPERSEDED}・検分2巡目 P1-1）。
     *
     * <p>退会取消の復旧処理は {@code cancel_at_period_end=true} しか見ないため、<b>退会取消のあとに
     * 本人が改めて明示解約した</b>場合、その新しい意思まで解除してしまう。人が新しい判断を下した瞬間に
     * 由来の記録を終端化することで、以後の復旧対象から外す。</p>
     */
    /*
     * 【伝播は REQUIRED（既定）にする】。本メソッドだけは呼び出し元（利用者の解約 API）の
     * トランザクションに参加させる。外部 API 呼び出しを含まない純粋な DB 更新であり、
     * REQUIRES_NEW にすると「解約そのものがロールバックしたのに由来の無効化だけが残る」——
     * すなわち退会由来の予約を復旧できなくなる——という取り違えが生じるため。
     * 解約が成立したときだけ由来が上書きされるのが正しい（Codex 検分4巡目 C）。
     */
    @Transactional
    public void supersedeByUserDecision(UUID subscriptionId) {
        // 【要】PENDING も対象に含める（Codex 検分3巡目 P1-3）。進行中の古い退会処理が PENDING の間に
        // 「退会取消 → 本人の明示解約」が入ると、SUCCEEDED/RESTORING だけを対象にした無効化は no-op に
        // なり、その後に復旧処理がその行を退会由来と誤認して【本人の明示解約】を解除してしまう。
        cancellationRepository.findBySubscriptionIdForUpdate(subscriptionId)
                .filter(MembershipPayerWithdrawalCancellationEntity::isRestorable)
                .ifPresent(record -> {
                    record.markSuperseded();
                    cancellationRepository.saveAndFlush(record);
                    log.info("払い手退会由来の期末解約記録を本人操作により無効化しました subscriptionId={}", subscriptionId);
                });
    }

    /**
     * Stripe へ発行すべき1件ぶんの対象。
     *
     * @param subscriptionId       継続課金 ID
     * @param stripeSubscriptionId Stripe Subscription ID（未連結なら null＝Stripe 操作は行えない）
     * @param withdrawalAttemptId  この作業が属する退会試行の識別子（{@code users.withdrawal_attempt_id}）。
     *                             <b>Stripe 呼び出しを跨いで持ち回り、確定トランザクションで再検証する</b>
     *                             （Codex 検分3巡目 P1-2・単点確認の指定設計）
     * @param attemptToken         退会試行ごとに一度だけ払い出す不変の識別子。
     *                             <b>Stripe 冪等キー</b>に使う。同一世代・同一操作の再試行では固定され、
     *                             別世代でのみ変わる（Codex 検分5巡目 P1-3・絞り込み確認 P1）
     */
    public record PreparedTarget(UUID subscriptionId, String stripeSubscriptionId,
            UUID withdrawalAttemptId, UUID attemptToken) {
    }

    /** 確定トランザクションの結末。 */
    public enum ApplyOutcome {
        /** DB へ期末解約を反映し、作業行を {@code SUCCEEDED} にした。 */
        APPLIED,
        /** 反映すべき状態になかった（webhook が先に終端化した等）。作業行は {@code SUPERSEDED}。 */
        SKIPPED,
        /**
         * Stripe 呼び出しの間に退会が取り消された（または別の退会試行に変わった）。
         * DB へは反映せず、作業行を {@code RESTORING}（＝Stripe 側の予約を取り消す必要がある）にした。
         */
        ABORTED_GENERATION_CHANGED
    }
}
