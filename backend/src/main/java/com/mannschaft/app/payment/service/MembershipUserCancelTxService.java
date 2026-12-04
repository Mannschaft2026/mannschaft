package com.mannschaft.app.payment.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.UuidV7;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.payment.MembershipBillingErrorCode;
import com.mannschaft.app.payment.MembershipSubscriptionCancelReason;
import com.mannschaft.app.payment.MembershipSubscriptionStatus;
import com.mannschaft.app.payment.entity.MembershipPayerWithdrawalCancellationEntity;
import com.mannschaft.app.payment.entity.MembershipPayerWithdrawalCancellationStatus;
import com.mannschaft.app.payment.entity.MembershipSubscriptionEntity;
import com.mannschaft.app.payment.repository.MembershipPayerWithdrawalCancellationRepository;
import com.mannschaft.app.payment.repository.MembershipSubscriptionRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 利用者（払い手本人・後見保護者）による期末解約の<b>DB 区間</b>（CMP-261203-2043）。
 *
 * <p>解約 API（{@link MembershipUserCancelService#cancel}）は Stripe 呼び出しを DB トランザクションの外に置くため、
 * 「意図の記録（{@link #prepare}・tx1）→ Stripe → 確定（{@link #complete}・tx2）」に分け、DB 区間をこの別 Bean
 * （プロキシ経由）へ置く（手本: {@link MembershipEligibilityLossTxService}）。どちらも {@code REQUIRES_NEW} で、
 * {@code findByIdForUpdate} の行ロックの下で状態を取り直して再検証する。行ロックは
 * {@code customer.subscription.deleted} webhook（同じ行のロックを取る）と直列化し、古い ACTIVE エンティティを
 * 保持したままの UPDATE が webhook の CANCELLED を上書きする lost update を防ぐ。</p>
 *
 * <h2>なぜ意図を先に残すか</h2>
 * <p>従来は「Stripe（{@code cancel_at_period_end=true}）→ DB 保存」の順で冪等キーは契約ごとの固定値だった。DB 保存が
 * 失敗すると「DB=予約なし／Stripe=予約中」が残り、どこにも意図が無いため updated webhook からも日次バッチからも
 * 見えなかった。発行の前に {@code user_cancel_intent_id} を残し、Stripe の冪等キーをその意図
 * （{@code sub-cancel-{意図}}）にする。再試行は同じ意図を使い回すので同じキーで収束し、
 * {@code customer.subscription.updated}（{@link #applyStripeObservation}）と日次整合（{@link #reconcileIntent}）が
 * 「意図あり かつ Stripe=予約中」を USER で確定する。</p>
 *
 * <h2>由来不明のずれの警報</h2>
 * <p>Stripe=予約中・DB=予約なしで、利用者解約の意図も、適格喪失の意図も、払い手退会の非終端の作業行も無い場合は、
 * 由来が分からない。DB は変えずに ERROR（接頭辞 {@value #DRIFT_ERROR}）と Micrometer カウンタ
 * {@value #DRIFT_METRIC}{@code {direction=stripe_ahead,origin=unknown}} で知らせる（運用の調査に委ねる）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MembershipUserCancelTxService {

    /** 由来不明の Stripe/DB のずれを示すログ接頭辞（監視の検索キー）。 */
    public static final String DRIFT_ERROR = "会費契約[STRIPE_DB_DRIFT]";

    /** 由来不明の Stripe/DB のずれのカウンタ名。 */
    public static final String DRIFT_METRIC = "membership.subscription.stripe_drift";

    /** 期末解約を予約できる状態（PENDING は初回課金前で対象外・終端は対象外）。 */
    static final List<MembershipSubscriptionStatus> TARGET_STATUSES =
            List.of(MembershipSubscriptionStatus.ACTIVE, MembershipSubscriptionStatus.PAST_DUE);

    private final MembershipSubscriptionRepository membershipSubscriptionRepository;
    private final MembershipPayerWithdrawalTxService payerWithdrawalTxService;
    private final MembershipPayerWithdrawalCancellationRepository payerWithdrawalCancellationRepository;
    private final MeterRegistry meterRegistry;

    /**
     * tx1 の結果（Stripe へ発行する材料）。
     *
     * @param subscriptionId       契約 ID
     * @param stripeSubscriptionId Stripe Subscription ID（tx1 が未連結を 409 で弾くため非 null）
     * @param intentId             記録した（または残っていた）意図。Stripe の冪等キー {@code sub-cancel-{意図}} に使う
     */
    public record PreparedCancel(UUID subscriptionId, String stripeSubscriptionId, UUID intentId) {
    }

    /** tx2 の結末。 */
    public enum CompleteOutcome {
        /** この意図で USER の期末解約を確定した。 */
        CONFIRMED,
        /** 意図は既に別経路（updated webhook・日次整合）が確定済みで、DB は予約中。 */
        ALREADY_CONFIRMED,
        /** ロック後の再検証で ACTIVE/PAST_DUE でなくなっていた（終端化など）。意図は消した。 */
        NOT_ACTIVE,
        /** 行が消えていた（論理削除）。 */
        NOT_FOUND,
        /** 意図が振り直されていた（払い手退会の復旧が着手した等）。確定せず、意図は残す。 */
        SUPERSEDED
    }

    /** {@link #applyStripeObservation} の結末。 */
    public enum ObservationOutcome {
        /** 利用者解約の意図があり、Stripe が予約中だったので USER で確定した。 */
        CONFIRMED_USER,
        /** 由来不明の stripe_ahead のずれを警報した（DB は変えない）。 */
        DRIFT_ALERTED,
        /** 適格喪失の意図・払い手退会の非終端の作業行があり、そちらの処理に任せる。 */
        OTHER_ORIGIN_IN_FLIGHT,
        /** Stripe と DB は（stripe_ahead の向きでは）揃っている。 */
        CONSISTENT,
        /** 対象外（行が無い・ACTIVE/PAST_DUE でない）。 */
        NOT_APPLICABLE
    }

    /** {@link #reconcileIntent} の結末。 */
    public enum ReconcileOutcome {
        /** Stripe が予約中だったので USER で確定した。 */
        CONFIRMED_USER,
        /** Stripe が予約しないまま期限を過ぎた意図を消した。 */
        EXPIRED,
        /** Stripe は予約していないが、意図はまだ期限内（再試行中の可能性がある）。 */
        WAITING,
        /** 対象外（意図が無い・振り直された・ACTIVE/PAST_DUE でない）。 */
        NOT_APPLICABLE
    }

    /**
     * 日次整合の読み取りビュー。
     *
     * @param subscriptionId       契約 ID
     * @param stripeSubscriptionId Stripe Subscription ID
     * @param intentId             残っている利用者解約の意図
     */
    public record IntentSnapshot(UUID subscriptionId, String stripeSubscriptionId, UUID intentId) {
    }

    /**
     * tx1: 行ロック → 判定 → 意図の記録（残っていれば再利用）。
     *
     * <p>判定の順序は従来と同じ（不在 404 → 権原 404 → 状態 409 → Stripe 未連結 409）。権原の評価（保護者リンクなど
     * 他ドメインの読み取り）は呼び出し側が<b>このトランザクションの外</b>で済ませ、その評価の根拠になった払い手・受益者を
     * 渡す。ロック後にそれが変わっていれば、権原の評価が古いので不在と同じ 404 にする（存在オラクルを作らない）。</p>
     *
     * @param subscriptionId       契約 ID
     * @param authorizedPayer      権原を評価したときの払い手
     * @param authorizedBeneficiary 権原を評価したときの受益者
     * @return Stripe へ発行する材料
     * @throws BusinessException 不在・権原の前提が変わった（404 {@code SUBSCRIPTION_NOT_FOUND}）、
     *                           ACTIVE/PAST_DUE でない・Stripe 未連結（409 {@code SUBSCRIPTION_NOT_ACTIVE}）
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public PreparedCancel prepare(UUID subscriptionId, Long authorizedPayer, Long authorizedBeneficiary) {
        MembershipSubscriptionEntity subscription = membershipSubscriptionRepository.findByIdForUpdate(subscriptionId)
                .orElseThrow(() -> new BusinessException(MembershipBillingErrorCode.SUBSCRIPTION_NOT_FOUND));
        if (!Objects.equals(authorizedPayer, subscription.getPayerUserId())
                || !Objects.equals(authorizedBeneficiary, subscription.getBeneficiaryUserId())) {
            log.info("継続課金 解約 拒否（権原の評価後に払い手/受益者が変わった）: subscriptionId={}", subscriptionId);
            throw new BusinessException(MembershipBillingErrorCode.SUBSCRIPTION_NOT_FOUND);
        }
        if (!TARGET_STATUSES.contains(subscription.getStatus())) {
            throw new BusinessException(MembershipBillingErrorCode.SUBSCRIPTION_NOT_ACTIVE);
        }
        if (subscription.getStripeSubscriptionId() == null) {
            log.warn("継続課金 解約 不能（stripe_subscription_id 未連結・異常）: subscriptionId={}", subscriptionId);
            throw new BusinessException(MembershipBillingErrorCode.SUBSCRIPTION_NOT_ACTIVE);
        }
        if (subscription.getUserCancelIntentId() == null) {
            subscription.recordUserCancelIntent(UuidV7.generate());
            membershipSubscriptionRepository.saveAndFlush(subscription);
        }
        return new PreparedCancel(subscriptionId, subscription.getStripeSubscriptionId(),
                subscription.getUserCancelIntentId());
    }

    /**
     * tx2: 行ロック → 世代（意図）の照合 → ACTIVE/PAST_DUE の再検証 → USER の期末解約の確定 → 期末日 → 意図の消去 →
     * 払い手退会の作業行の無効化。
     *
     * <p>tx1 と tx2 の間に updated webhook・日次整合が先に確定していれば（意図は消え、DB は予約中）
     * {@link CompleteOutcome#ALREADY_CONFIRMED}。意図が振り直されていれば確定しない（{@link CompleteOutcome#SUPERSEDED}・
     * 意図は残す）。</p>
     *
     * @param subscriptionId           契約 ID
     * @param intentId                 tx1 が返した意図
     * @param currentPeriodEndEpochSec Stripe が返した期末の unix 秒（不明なら null）
     * @return 結末
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public CompleteOutcome complete(UUID subscriptionId, UUID intentId, Long currentPeriodEndEpochSec) {
        Optional<MembershipSubscriptionEntity> locked = membershipSubscriptionRepository.findByIdForUpdate(subscriptionId);
        if (locked.isEmpty()) {
            return CompleteOutcome.NOT_FOUND;
        }
        MembershipSubscriptionEntity subscription = locked.get();
        if (!TARGET_STATUSES.contains(subscription.getStatus())) {
            // 終端化（subscription.deleted 等）した契約の意図は役目を終えている。日次整合も ACTIVE/PAST_DUE しか見ない。
            if (subscription.getUserCancelIntentId() != null) {
                subscription.clearUserCancelIntent();
                membershipSubscriptionRepository.saveAndFlush(subscription);
            }
            log.info("継続課金 解約: 確定時に ACTIVE/PAST_DUE でなくなっていました subscriptionId={}, status={}",
                    subscriptionId, subscription.getStatus());
            return CompleteOutcome.NOT_ACTIVE;
        }
        if (intentId.equals(subscription.getUserCancelIntentId())) {
            confirmUserCancel(subscription, currentPeriodEndEpochSec);
            return CompleteOutcome.CONFIRMED;
        }
        if (subscription.getUserCancelIntentId() == null && Boolean.TRUE.equals(subscription.getCancelAtPeriodEnd())) {
            log.info("継続課金 解約: 意図は別経路（updated webhook・日次整合）で確定済みです subscriptionId={}",
                    subscriptionId);
            return CompleteOutcome.ALREADY_CONFIRMED;
        }
        log.warn("継続課金 解約: 意図が振り直されていたため確定しません（再試行で収束します） subscriptionId={}",
                subscriptionId);
        return CompleteOutcome.SUPERSEDED;
    }

    /**
     * {@code customer.subscription.updated} で読み直した Stripe の実状態を、会費契約へ照らす（webhook の tx に参加する）。
     *
     * <ul>
     *   <li>Stripe=予約中 かつ 利用者解約の意図あり → USER で確定し、意図を消す。</li>
     *   <li>Stripe=予約中・DB=予約なし・意図なし で、適格喪失の意図または払い手退会の非終端の作業行がある → 何もしない
     *       （それぞれの確定・再試行に任せる）。</li>
     *   <li>同じく、どれも無い → 由来不明のずれとして警報する（DB は変えない）。</li>
     * </ul>
     *
     * <p>Stripe 側が終端・不在の場合は呼び出し側が WARN だけにする（CMP-261203-2156 の範囲）。</p>
     *
     * @param stripeSubscriptionId Stripe Subscription ID
     * @param detail               Stripe から読み直した実状態（非 null・終端でない）
     * @return 結末
     */
    @Transactional
    public ObservationOutcome applyStripeObservation(String stripeSubscriptionId,
                                                     StripePaymentProvider.SubscriptionDetail detail) {
        Optional<MembershipSubscriptionEntity> locked =
                membershipSubscriptionRepository.findByStripeSubscriptionIdForUpdate(stripeSubscriptionId);
        if (locked.isEmpty() || !TARGET_STATUSES.contains(locked.get().getStatus())) {
            return ObservationOutcome.NOT_APPLICABLE;
        }
        MembershipSubscriptionEntity subscription = locked.get();
        if (!detail.cancelAtPeriodEnd()) {
            return ObservationOutcome.CONSISTENT;
        }
        if (subscription.getUserCancelIntentId() != null) {
            confirmUserCancel(subscription, detail.currentPeriodEnd());
            log.info("継続課金 解約: updated webhook で Stripe の予約を確認し、利用者の期末解約を確定しました subscriptionId={}",
                    subscription.getId());
            return ObservationOutcome.CONFIRMED_USER;
        }
        if (Boolean.TRUE.equals(subscription.getCancelAtPeriodEnd())) {
            return ObservationOutcome.CONSISTENT;
        }
        if (subscription.getEligibilityCancelIntentId() != null || hasNonTerminalWithdrawalRecord(subscription.getId())) {
            log.info("継続課金: Stripe は期末解約の予約中・DB は予約なしですが、適格喪失または払い手退会の処理が進行中のため"
                    + "そちらに任せます subscriptionId={}", subscription.getId());
            return ObservationOutcome.OTHER_ORIGIN_IN_FLIGHT;
        }
        log.error(DRIFT_ERROR + " Stripe は期末解約の予約中ですが DB は予約なしで、由来（利用者解約の意図・適格喪失の意図・"
                        + "払い手退会の作業行）が見つかりません。DB は変えません。Stripe の操作履歴を確認してください "
                        + "direction=stripe_ahead, origin=unknown, subscriptionId={}, stripeSub={}",
                subscription.getId(), stripeSubscriptionId);
        Counter.builder(DRIFT_METRIC)
                .tag("direction", "stripe_ahead")
                .tag("origin", "unknown")
                .description("会費契約の Stripe と DB の期末解約予約のずれ（由来不明）の検出回数")
                .register(meterRegistry)
                .increment();
        return ObservationOutcome.DRIFT_ALERTED;
    }

    /**
     * 日次整合: 利用者解約の意図が残る契約の Stripe 実状態を照らす（行ロック・{@code REQUIRES_NEW}）。
     *
     * @param subscriptionId 契約 ID
     * @param intentId       判定前に読んだ意図（変わっていたら何もしない）
     * @param detail         Stripe から読み直した実状態（非 null・終端でない）
     * @param now            現在時刻
     * @param expireAfter    Stripe が予約しないまま意図を残しておく期限
     * @return 結末
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ReconcileOutcome reconcileIntent(UUID subscriptionId, UUID intentId,
                                            StripePaymentProvider.SubscriptionDetail detail,
                                            Instant now, Duration expireAfter) {
        Optional<MembershipSubscriptionEntity> locked = membershipSubscriptionRepository.findByIdForUpdate(subscriptionId);
        if (locked.isEmpty() || !TARGET_STATUSES.contains(locked.get().getStatus())
                || !intentId.equals(locked.get().getUserCancelIntentId())) {
            return ReconcileOutcome.NOT_APPLICABLE;
        }
        MembershipSubscriptionEntity subscription = locked.get();
        if (detail.cancelAtPeriodEnd()) {
            confirmUserCancel(subscription, detail.currentPeriodEnd());
            log.info("継続課金 解約の日次整合: Stripe の予約を確認し、利用者の期末解約を確定しました subscriptionId={}",
                    subscriptionId);
            return ReconcileOutcome.CONFIRMED_USER;
        }
        Instant createdAt = intentCreatedAt(intentId);
        if (Duration.between(createdAt, now).compareTo(expireAfter) > 0) {
            subscription.clearUserCancelIntent();
            membershipSubscriptionRepository.saveAndFlush(subscription);
            log.warn("継続課金 解約の日次整合: Stripe が予約しないまま {} 時間を過ぎた利用者解約の意図を消しました"
                            + "（解約は成立していません） subscriptionId={}, intentCreatedAt={}",
                    expireAfter.toHours(), subscriptionId, createdAt);
            return ReconcileOutcome.EXPIRED;
        }
        return ReconcileOutcome.WAITING;
    }

    /** 日次整合の対象（ACTIVE/PAST_DUE・利用者解約の意図あり・Stripe 連結済み）を読む。対象外なら空。 */
    @Transactional(readOnly = true)
    public Optional<IntentSnapshot> findPendingIntent(UUID subscriptionId) {
        return membershipSubscriptionRepository.findByIdAndDeletedAtIsNull(subscriptionId)
                .filter(s -> TARGET_STATUSES.contains(s.getStatus()))
                .filter(s -> s.getUserCancelIntentId() != null && s.getStripeSubscriptionId() != null)
                .map(s -> new IntentSnapshot(s.getId(), s.getStripeSubscriptionId(), s.getUserCancelIntentId()));
    }

    /** UUIDv7 の先頭 48 ビット（unix ミリ秒）から意図の作成時刻を取り出す。 */
    static Instant intentCreatedAt(UUID intentId) {
        return Instant.ofEpochMilli(intentId.getMostSignificantBits() >>> 16);
    }

    /**
     * USER の期末解約を確定する（呼び出し側のロック・トランザクションの中で）。
     *
     * <p>受益者の適格喪失（ELIGIBILITY_LOST）で既に予約済みなら由来を上書きしない（「所属終了により終了」の表示を保つ）。
     * 払い手退会由来（PAYER_WITHDRAWAL）の予約は USER へ上書きし、退会取消の復旧対象（作業行）から外す
     * （外さないと、遅れて届いた退会取消の復旧がこの新しい意思まで解除する）。</p>
     */
    private void confirmUserCancel(MembershipSubscriptionEntity subscription, Long currentPeriodEndEpochSec) {
        if (!(Boolean.TRUE.equals(subscription.getCancelAtPeriodEnd())
                && subscription.getCancelReason() == MembershipSubscriptionCancelReason.ELIGIBILITY_LOST)) {
            subscription.scheduleCancelAtPeriodEnd(MembershipSubscriptionCancelReason.USER);
        }
        if (currentPeriodEndEpochSec != null) {
            LocalDate periodEnd = Instant.ofEpochSecond(currentPeriodEndEpochSec)
                    .atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toLocalDate();
            subscription.applyCurrentPeriod(null, periodEnd);
        }
        subscription.clearUserCancelIntent();
        membershipSubscriptionRepository.saveAndFlush(subscription);
        // 同じ tx に参加して作業行を SUPERSEDED にする（外部 API を含まない純粋な DB 更新）。
        payerWithdrawalTxService.supersedeByUserDecision(subscription.getId());
    }

    private boolean hasNonTerminalWithdrawalRecord(UUID subscriptionId) {
        return payerWithdrawalCancellationRepository.findBySubscriptionId(subscriptionId)
                .map(MembershipPayerWithdrawalCancellationEntity::getStatus)
                .filter(MembershipPayerWithdrawalCancellationStatus.NON_TERMINAL::contains)
                .isPresent();
    }
}
