package com.mannschaft.app.payment;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.UuidV7;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.entity.MembershipPayerWithdrawalCancellationEntity;
import com.mannschaft.app.payment.entity.MembershipPayerWithdrawalCancellationStatus;
import com.mannschaft.app.payment.entity.MembershipSubscriptionEntity;
import com.mannschaft.app.payment.repository.MembershipPayerWithdrawalCancellationRepository;
import com.mannschaft.app.payment.repository.MembershipSubscriptionRepository;
import com.mannschaft.app.payment.service.MembershipPayerWithdrawalTxService;
import com.mannschaft.app.payment.service.MembershipUserCancelTxService;
import com.mannschaft.app.payment.service.MembershipUserCancelTxService.CompleteOutcome;
import com.mannschaft.app.payment.service.MembershipUserCancelTxService.ObservationOutcome;
import com.mannschaft.app.payment.service.MembershipUserCancelTxService.PreparedCancel;
import com.mannschaft.app.payment.service.MembershipUserCancelTxService.ReconcileOutcome;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * CMP-261203-2043: {@link MembershipUserCancelTxService}（利用者の期末解約の DB 区間）の単体テスト。
 *
 * <p>tx1（意図の記録・再利用・判定）、tx2（世代の照合・USER の確定・ELIGIBILITY_LOST を上書きしない・終端化）、
 * updated webhook の照合（意図あり → 確定／由来不明 → 警報＋カウンタ／他の由来が進行中 → 何もしない）、
 * 日次整合（Stripe=予約中 → 確定／予約なしで 24 時間超 → 意図を消す）を検証する。行ロック・REQUIRES_NEW の実挙動は
 * {@code MembershipUserCancelIntentIT}（実 MySQL）で検証する。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("MembershipUserCancelTxService 単体テスト（CMP-261203-2043）")
class MembershipUserCancelTxServiceTest {

    @Mock private MembershipSubscriptionRepository membershipSubscriptionRepository;
    @Mock private MembershipPayerWithdrawalTxService payerWithdrawalTxService;
    @Mock private MembershipPayerWithdrawalCancellationRepository cancellationRepository;

    private SimpleMeterRegistry meterRegistry;
    private MembershipUserCancelTxService service;

    private static final UUID SUB_ID = UUID.fromString("019607a0-0000-7000-8000-0000000000d1");
    private static final Long PAYER = 100L;
    private static final Long BENEFICIARY = 200L;
    private static final String STRIPE_SUB = "sub_uc";
    private static final long PERIOD_END_EPOCH = LocalDate.of(2027, 1, 31).atStartOfDay(ZoneOffset.UTC)
            .toEpochSecond();

    /** tx1 の「今」（固定時計）。 */
    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        service = new MembershipUserCancelTxService(membershipSubscriptionRepository, payerWithdrawalTxService,
                cancellationRepository, meterRegistry, Clock.fixed(NOW, ZoneOffset.UTC));
        given(membershipSubscriptionRepository.saveAndFlush(any())).willAnswer(inv -> inv.getArgument(0));
    }

    private MembershipSubscriptionEntity subscription(MembershipSubscriptionStatus status) {
        MembershipSubscriptionEntity s = MembershipSubscriptionEntity.builder()
                .paymentItemId(1L)
                .beneficiaryUserId(BENEFICIARY)
                .payerUserId(PAYER)
                .scopeKind(ScopeKind.TEAM).scopeId(50L)
                .payeeConnectAccountId(UUID.randomUUID())
                .billingInterval(BillingInterval.MONTHLY)
                .status(status)
                .feePolicyKey("DEFAULT")
                .faceAmount(3000).currency("JPY")
                .stripeSubscriptionId(STRIPE_SUB)
                .cancelAtPeriodEnd(false)
                .build();
        s.setId(SUB_ID);
        return s;
    }

    private void lockedById(MembershipSubscriptionEntity s) {
        given(membershipSubscriptionRepository.findByIdForUpdate(SUB_ID)).willReturn(Optional.of(s));
    }

    private void lockedByStripeId(MembershipSubscriptionEntity s) {
        given(membershipSubscriptionRepository.findByStripeSubscriptionIdForUpdate(STRIPE_SUB))
                .willReturn(Optional.of(s));
    }

    private static StripePaymentProvider.SubscriptionDetail stripe(boolean cancelAtPeriodEnd) {
        return new StripePaymentProvider.SubscriptionDetail(STRIPE_SUB, "active", cancelAtPeriodEnd,
                null, PERIOD_END_EPOCH, null, Map.of());
    }

    /** UUIDv7 の先頭 48 ビット（unix ミリ秒）。 */
    private static Instant createdAt(UUID uuid) {
        return Instant.ofEpochMilli(uuid.getMostSignificantBits() >>> 16);
    }

    private double driftCount() {
        var counter = meterRegistry.find(MembershipUserCancelTxService.DRIFT_METRIC)
                .tag("direction", "stripe_ahead").tag("origin", "unknown").counter();
        return counter == null ? 0 : counter.count();
    }

    // ═════════════════════════════════════ tx1 ═════════════════════════════════════

    @Nested
    @DisplayName("prepare（tx1）")
    class Prepare {

        @Test
        @DisplayName("意図が無ければ UUIDv7 の意図を記録して返す")
        void 意図を記録する() {
            MembershipSubscriptionEntity s = subscription(MembershipSubscriptionStatus.ACTIVE);
            lockedById(s);

            PreparedCancel prepared = service.prepare(SUB_ID, PAYER, BENEFICIARY);

            assertThat(prepared.intentId()).isNotNull().isEqualTo(s.getUserCancelIntentId());
            assertThat(prepared.intentId().version()).isEqualTo(7);
            assertThat(createdAt(prepared.intentId())).as("意図は wallClock で採番する").isEqualTo(NOW);
            assertThat(prepared.stripeSubscriptionId()).isEqualTo(STRIPE_SUB);
            verify(membershipSubscriptionRepository).saveAndFlush(s);
            assertThat(s.getCancelAtPeriodEnd()).as("tx1 は予約を書かない").isFalse();
        }

        @Test
        @DisplayName("AC2: 意図が残っていれば再利用する（同じ冪等キーで収束させる）")
        void 残っている意図を再利用する() {
            MembershipSubscriptionEntity s = subscription(MembershipSubscriptionStatus.PAST_DUE);
            UUID existing = UuidV7.generate(Clock.fixed(NOW.minus(Duration.ofHours(1)), ZoneOffset.UTC));
            s.recordUserCancelIntent(existing);
            lockedById(s);

            PreparedCancel prepared = service.prepare(SUB_ID, PAYER, BENEFICIARY);

            assertThat(prepared.intentId()).isEqualTo(existing);
            verify(membershipSubscriptionRepository, never()).saveAndFlush(any());
        }

        @Test
        @DisplayName("検分 major-3(a): 23 時間を超えて残る古い意図は再利用せず振り直す（Stripe の冪等キーの保持期間を越えない）")
        void 古い意図は振り直す() {
            MembershipSubscriptionEntity s = subscription(MembershipSubscriptionStatus.ACTIVE);
            UUID stale = UuidV7.generate(Clock.fixed(NOW.minus(Duration.ofHours(23).plusMinutes(1)), ZoneOffset.UTC));
            s.recordUserCancelIntent(stale);
            lockedById(s);

            PreparedCancel prepared = service.prepare(SUB_ID, PAYER, BENEFICIARY);

            assertThat(prepared.intentId()).isNotEqualTo(stale).isEqualTo(s.getUserCancelIntentId());
            assertThat(createdAt(prepared.intentId())).isEqualTo(NOW);
            verify(membershipSubscriptionRepository).saveAndFlush(s);
        }

        @Test
        @DisplayName("検分 major-3(b): abandonIntent は同じ世代の意図だけを消す（別の世代へ振り直されていれば触らない）")
        void 確定的エラーの意図を消す() {
            MembershipSubscriptionEntity s = subscription(MembershipSubscriptionStatus.ACTIVE);
            UUID intent = UuidV7.generate();
            s.recordUserCancelIntent(intent);
            lockedById(s);

            assertThat(service.abandonIntent(SUB_ID, UuidV7.generate())).isFalse();
            assertThat(s.getUserCancelIntentId()).isEqualTo(intent);

            assertThat(service.abandonIntent(SUB_ID, intent)).isTrue();
            assertThat(s.getUserCancelIntentId()).isNull();
            assertThat(s.getCancelAtPeriodEnd()).isFalse();
        }

        @Test
        @DisplayName("不在は 404・権原評価の後に払い手が変わっていても 404（存在オラクルを作らない）")
        void 不在と払い手の変化は404() {
            given(membershipSubscriptionRepository.findByIdForUpdate(SUB_ID)).willReturn(Optional.empty());
            assertThatThrownBy(() -> service.prepare(SUB_ID, PAYER, BENEFICIARY))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(MembershipBillingErrorCode.SUBSCRIPTION_NOT_FOUND);

            MembershipSubscriptionEntity s = subscription(MembershipSubscriptionStatus.ACTIVE);
            lockedById(s);
            assertThatThrownBy(() -> service.prepare(SUB_ID, 999L, BENEFICIARY))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(MembershipBillingErrorCode.SUBSCRIPTION_NOT_FOUND);
            assertThat(s.getUserCancelIntentId()).as("意図を書かない").isNull();
        }

        @Test
        @DisplayName("ロック後に ACTIVE/PAST_DUE でなければ 409・Stripe 未連結も 409（意図を書かない）")
        void 状態と未連結は409() {
            MembershipSubscriptionEntity cancelled = subscription(MembershipSubscriptionStatus.CANCELLED);
            lockedById(cancelled);
            assertThatThrownBy(() -> service.prepare(SUB_ID, PAYER, BENEFICIARY))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(MembershipBillingErrorCode.SUBSCRIPTION_NOT_ACTIVE);

            MembershipSubscriptionEntity unlinked = subscription(MembershipSubscriptionStatus.ACTIVE).toBuilder()
                    .stripeSubscriptionId(null).build();
            unlinked.setId(SUB_ID);
            lockedById(unlinked);
            assertThatThrownBy(() -> service.prepare(SUB_ID, PAYER, BENEFICIARY))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(MembershipBillingErrorCode.SUBSCRIPTION_NOT_ACTIVE);
            verify(membershipSubscriptionRepository, never()).saveAndFlush(any());
        }
    }

    // ═════════════════════════════════════ tx2 ═════════════════════════════════════

    @Nested
    @DisplayName("complete（tx2）")
    class Complete {

        @Test
        @DisplayName("意図が一致 → USER で確定・期末日・意図の消去・払い手退会の作業行の無効化")
        void 意図が一致すれば確定する() {
            MembershipSubscriptionEntity s = subscription(MembershipSubscriptionStatus.ACTIVE);
            UUID intent = UuidV7.generate();
            s.recordUserCancelIntent(intent);
            lockedById(s);

            assertThat(service.complete(SUB_ID, intent, PERIOD_END_EPOCH)).isEqualTo(CompleteOutcome.CONFIRMED);

            assertThat(s.getCancelAtPeriodEnd()).isTrue();
            assertThat(s.getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.USER);
            assertThat(s.getCurrentPeriodEnd()).isNotNull();
            assertThat(s.getUserCancelIntentId()).isNull();
            verify(membershipSubscriptionRepository).saveAndFlush(s);
            verify(payerWithdrawalTxService).supersedeByUserDecision(SUB_ID);
        }

        @Test
        @DisplayName("適格喪失（ELIGIBILITY_LOST）で予約済みなら由来を上書きしない（意図は消す）")
        void 適格喪失を上書きしない() {
            MembershipSubscriptionEntity s = subscription(MembershipSubscriptionStatus.ACTIVE);
            s.applyEligibilityLoss();
            UUID intent = UuidV7.generate();
            s.recordUserCancelIntent(intent);
            lockedById(s);

            assertThat(service.complete(SUB_ID, intent, null)).isEqualTo(CompleteOutcome.CONFIRMED);

            assertThat(s.getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.ELIGIBILITY_LOST);
            assertThat(s.getUserCancelIntentId()).isNull();
        }

        @Test
        @DisplayName("払い手退会由来（PAYER_WITHDRAWAL）の予約は USER へ上書きする")
        void 払い手退会由来はUSERへ上書きする() {
            MembershipSubscriptionEntity s = subscription(MembershipSubscriptionStatus.ACTIVE);
            s.scheduleCancelAtPeriodEnd(MembershipSubscriptionCancelReason.PAYER_WITHDRAWAL);
            UUID intent = UuidV7.generate();
            s.recordUserCancelIntent(intent);
            lockedById(s);

            assertThat(service.complete(SUB_ID, intent, null)).isEqualTo(CompleteOutcome.CONFIRMED);

            assertThat(s.getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.USER);
            verify(payerWithdrawalTxService).supersedeByUserDecision(SUB_ID);
        }

        @Test
        @DisplayName("AC4: 意図が既に消え DB が予約中（updated webhook・日次整合が先に確定）→ ALREADY_CONFIRMED・書かない")
        void 別経路で確定済み() {
            MembershipSubscriptionEntity s = subscription(MembershipSubscriptionStatus.ACTIVE);
            s.scheduleCancelAtPeriodEnd(MembershipSubscriptionCancelReason.USER);
            lockedById(s);

            assertThat(service.complete(SUB_ID, UuidV7.generate(), PERIOD_END_EPOCH))
                    .isEqualTo(CompleteOutcome.ALREADY_CONFIRMED);
            verify(membershipSubscriptionRepository, never()).saveAndFlush(any());
        }

        @Test
        @DisplayName("意図が振り直されていた → SUPERSEDED・確定しない（意図は残す）")
        void 振り直しは確定しない() {
            MembershipSubscriptionEntity s = subscription(MembershipSubscriptionStatus.ACTIVE);
            UUID rotated = UuidV7.generate();
            s.recordUserCancelIntent(rotated);
            lockedById(s);

            assertThat(service.complete(SUB_ID, UuidV7.generate(), PERIOD_END_EPOCH))
                    .isEqualTo(CompleteOutcome.SUPERSEDED);
            assertThat(s.getCancelAtPeriodEnd()).isFalse();
            assertThat(s.getUserCancelIntentId()).isEqualTo(rotated);
            verify(membershipSubscriptionRepository, never()).saveAndFlush(any());
        }

        @Test
        @DisplayName("AC10: ロック後に CANCELLED（subscription.deleted が先）→ NOT_ACTIVE・CANCELLED を上書きせず意図だけ消す")
        void 終端化していれば上書きしない() {
            MembershipSubscriptionEntity s = subscription(MembershipSubscriptionStatus.ACTIVE);
            UUID intent = UuidV7.generate();
            s.recordUserCancelIntent(intent);
            s.markCancelled();
            lockedById(s);

            assertThat(service.complete(SUB_ID, intent, PERIOD_END_EPOCH)).isEqualTo(CompleteOutcome.NOT_ACTIVE);
            assertThat(s.getStatus()).isEqualTo(MembershipSubscriptionStatus.CANCELLED);
            assertThat(s.getUserCancelIntentId()).isNull();
            verify(payerWithdrawalTxService, never()).supersedeByUserDecision(any());
        }
    }

    // ═════════════════════════════════════ updated webhook ═════════════════════════════════════

    @Nested
    @DisplayName("applyStripeObservation（customer.subscription.updated）")
    class Observation {

        @Test
        @DisplayName("AC1/AC4: DB=予約なし・Stripe=予約中・意図あり → USER で確定し意図を消す（警報しない）")
        void 意図ありは確定() {
            MembershipSubscriptionEntity s = subscription(MembershipSubscriptionStatus.ACTIVE);
            UUID intent = UuidV7.generate();
            s.recordUserCancelIntent(intent);
            lockedByStripeId(s);

            assertThat(service.applyStripeObservation(STRIPE_SUB, intent, stripe(true)))
                    .isEqualTo(ObservationOutcome.CONFIRMED_USER);
            assertThat(s.getCancelAtPeriodEnd()).isTrue();
            assertThat(s.getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.USER);
            assertThat(s.getUserCancelIntentId()).isNull();
            assertThat(driftCount()).isZero();
        }

        @Test
        @DisplayName("AC3: 意図も作業行も無いずれ → DRIFT_ALERTED・カウンタ +1・DB は変えない")
        void 由来不明は警報() {
            MembershipSubscriptionEntity s = subscription(MembershipSubscriptionStatus.ACTIVE);
            lockedByStripeId(s);
            given(cancellationRepository.findBySubscriptionId(SUB_ID)).willReturn(Optional.empty());

            assertThat(service.applyStripeObservation(STRIPE_SUB, null, stripe(true)))
                    .isEqualTo(ObservationOutcome.DRIFT_ALERTED);
            assertThat(driftCount()).isEqualTo(1.0);
            assertThat(s.getCancelAtPeriodEnd()).isFalse();
            verify(membershipSubscriptionRepository, never()).saveAndFlush(any());
        }

        @Test
        @DisplayName("AC3: 払い手退会の作業行が終端（SUCCEEDED 等）なら由来不明として警報する")
        void 終端の作業行は由来にならない() {
            MembershipSubscriptionEntity s = subscription(MembershipSubscriptionStatus.ACTIVE);
            lockedByStripeId(s);
            given(cancellationRepository.findBySubscriptionId(SUB_ID)).willReturn(Optional.of(
                    MembershipPayerWithdrawalCancellationEntity.builder().subscriptionId(SUB_ID)
                            .status(MembershipPayerWithdrawalCancellationStatus.SUPERSEDED).build()));

            assertThat(service.applyStripeObservation(STRIPE_SUB, null, stripe(true)))
                    .isEqualTo(ObservationOutcome.DRIFT_ALERTED);
            assertThat(driftCount()).isEqualTo(1.0);
        }

        @Test
        @DisplayName("AC5: 適格喪失の意図あり・払い手退会の作業行が非終端 → 何もしない（警報しない）")
        void 他の由来が進行中なら何もしない() {
            MembershipSubscriptionEntity eligibility = subscription(MembershipSubscriptionStatus.ACTIVE);
            eligibility.recordEligibilityCancelIntent(UuidV7.generate());
            lockedByStripeId(eligibility);
            assertThat(service.applyStripeObservation(STRIPE_SUB, null, stripe(true)))
                    .isEqualTo(ObservationOutcome.OTHER_ORIGIN_IN_FLIGHT);

            for (MembershipPayerWithdrawalCancellationStatus status
                    : MembershipPayerWithdrawalCancellationStatus.NON_TERMINAL) {
                MembershipSubscriptionEntity withdrawing = subscription(MembershipSubscriptionStatus.ACTIVE);
                lockedByStripeId(withdrawing);
                given(cancellationRepository.findBySubscriptionId(SUB_ID)).willReturn(Optional.of(
                        MembershipPayerWithdrawalCancellationEntity.builder().subscriptionId(SUB_ID)
                                .status(status).build()));
                assertThat(service.applyStripeObservation(STRIPE_SUB, null, stripe(true)))
                        .as("作業行 %s", status).isEqualTo(ObservationOutcome.OTHER_ORIGIN_IN_FLIGHT);
                assertThat(withdrawing.getCancelAtPeriodEnd()).isFalse();
            }
            assertThat(driftCount()).isZero();
            verify(membershipSubscriptionRepository, never()).saveAndFlush(any());
        }

        @Test
        @DisplayName("検分 major-2: Stripe を読む前に控えた意図と世代が違う（振り直し・読んだ後の作成）→ 確定しない・警報しない")
        void 世代が違えば確定しない() {
            MembershipSubscriptionEntity rotated = subscription(MembershipSubscriptionStatus.ACTIVE);
            UUID observed = UuidV7.generate();
            rotated.recordUserCancelIntent(UuidV7.generate());
            lockedByStripeId(rotated);
            assertThat(service.applyStripeObservation(STRIPE_SUB, observed, stripe(true)))
                    .isEqualTo(ObservationOutcome.INTENT_NOT_OBSERVED);

            MembershipSubscriptionEntity createdAfter = subscription(MembershipSubscriptionStatus.ACTIVE);
            createdAfter.recordUserCancelIntent(UuidV7.generate());
            lockedByStripeId(createdAfter);
            assertThat(service.applyStripeObservation(STRIPE_SUB, null, stripe(true)))
                    .as("読んだ時点で意図が無かった＝観測は意図より前").isEqualTo(ObservationOutcome.INTENT_NOT_OBSERVED);

            assertThat(rotated.getCancelAtPeriodEnd()).isFalse();
            assertThat(createdAfter.getCancelAtPeriodEnd()).isFalse();
            assertThat(driftCount()).isZero();
            verify(membershipSubscriptionRepository, never()).saveAndFlush(any());
        }

        @Test
        @DisplayName("検分 major-2/3(c): 同じ世代の意図でも、復旧中・払い手退会/適格喪失由来の予約・作業行・適格喪失の意図があれば USER にしない")
        void 他由来があれば意図があってもUSERにしない() {
            UUID intent = UuidV7.generate();

            MembershipSubscriptionEntity restoring = subscription(MembershipSubscriptionStatus.ACTIVE);
            restoring.recordUserCancelIntent(intent);
            lockedByStripeId(restoring);
            given(payerWithdrawalTxService.isRestoreInProgress(SUB_ID)).willReturn(true);
            assertThat(service.applyStripeObservation(STRIPE_SUB, intent, stripe(true)))
                    .isEqualTo(ObservationOutcome.OTHER_ORIGIN_IN_FLIGHT);
            given(payerWithdrawalTxService.isRestoreInProgress(SUB_ID)).willReturn(false);

            for (MembershipSubscriptionCancelReason reason : java.util.List.of(
                    MembershipSubscriptionCancelReason.PAYER_WITHDRAWAL,
                    MembershipSubscriptionCancelReason.ELIGIBILITY_LOST)) {
                MembershipSubscriptionEntity reserved = subscription(MembershipSubscriptionStatus.ACTIVE);
                reserved.scheduleCancelAtPeriodEnd(reason);
                reserved.recordUserCancelIntent(intent);
                lockedByStripeId(reserved);
                assertThat(service.applyStripeObservation(STRIPE_SUB, intent, stripe(true)))
                        .as("予約の由来 %s", reason).isEqualTo(ObservationOutcome.OTHER_ORIGIN_IN_FLIGHT);
                assertThat(reserved.getCancelReason()).isEqualTo(reason);
                assertThat(reserved.getUserCancelIntentId()).isEqualTo(intent);
            }

            MembershipSubscriptionEntity eligibility = subscription(MembershipSubscriptionStatus.ACTIVE);
            eligibility.recordUserCancelIntent(intent);
            eligibility.recordEligibilityCancelIntent(UuidV7.generate());
            lockedByStripeId(eligibility);
            assertThat(service.applyStripeObservation(STRIPE_SUB, intent, stripe(true)))
                    .isEqualTo(ObservationOutcome.OTHER_ORIGIN_IN_FLIGHT);

            MembershipSubscriptionEntity withdrawing = subscription(MembershipSubscriptionStatus.ACTIVE);
            withdrawing.recordUserCancelIntent(intent);
            lockedByStripeId(withdrawing);
            given(cancellationRepository.findBySubscriptionId(SUB_ID)).willReturn(Optional.of(
                    MembershipPayerWithdrawalCancellationEntity.builder().subscriptionId(SUB_ID)
                            .status(MembershipPayerWithdrawalCancellationStatus.PENDING).build()));
            assertThat(service.applyStripeObservation(STRIPE_SUB, intent, stripe(true)))
                    .isEqualTo(ObservationOutcome.OTHER_ORIGIN_IN_FLIGHT);

            verify(membershipSubscriptionRepository, never()).saveAndFlush(any());
            verify(payerWithdrawalTxService, never()).supersedeByUserDecision(any());
            assertThat(driftCount()).isZero();
        }

        @Test
        @DisplayName("Stripe=予約なし／DB も予約中 → CONSISTENT・何もしない")
        void 揃っていれば何もしない() {
            MembershipSubscriptionEntity s = subscription(MembershipSubscriptionStatus.ACTIVE);
            lockedByStripeId(s);
            assertThat(service.applyStripeObservation(STRIPE_SUB, null, stripe(false)))
                    .isEqualTo(ObservationOutcome.CONSISTENT);

            s.scheduleCancelAtPeriodEnd(MembershipSubscriptionCancelReason.USER);
            assertThat(service.applyStripeObservation(STRIPE_SUB, null, stripe(true)))
                    .isEqualTo(ObservationOutcome.CONSISTENT);
            assertThat(driftCount()).isZero();
            verify(membershipSubscriptionRepository, never()).saveAndFlush(any());
        }

        @Test
        @DisplayName("終端（CANCELLED）・行なし → NOT_APPLICABLE")
        void 対象外() {
            given(membershipSubscriptionRepository.findByStripeSubscriptionIdForUpdate(STRIPE_SUB))
                    .willReturn(Optional.empty());
            assertThat(service.applyStripeObservation(STRIPE_SUB, null, stripe(true)))
                    .isEqualTo(ObservationOutcome.NOT_APPLICABLE);

            MembershipSubscriptionEntity s = subscription(MembershipSubscriptionStatus.CANCELLED);
            lockedByStripeId(s);
            assertThat(service.applyStripeObservation(STRIPE_SUB, null, stripe(true)))
                    .isEqualTo(ObservationOutcome.NOT_APPLICABLE);
            assertThat(driftCount()).isZero();
        }
    }

    // ═════════════════════════════════════ 日次整合 ═════════════════════════════════════

    @Nested
    @DisplayName("reconcileIntent（日次整合）")
    class Reconcile {

        private final Instant now = Instant.parse("2026-12-05T18:40:00Z");

        @Test
        @DisplayName("AC1: 意図あり かつ Stripe=予約中 → USER で確定し意図を消す")
        void 予約中なら確定() {
            MembershipSubscriptionEntity s = subscription(MembershipSubscriptionStatus.ACTIVE);
            UUID intent = UuidV7.generate(Clock.fixed(now.minus(Duration.ofHours(30)), ZoneOffset.UTC));
            s.recordUserCancelIntent(intent);
            lockedById(s);

            assertThat(service.reconcileIntent(SUB_ID, intent, stripe(true), now, Duration.ofHours(24)))
                    .isEqualTo(ReconcileOutcome.CONFIRMED_USER);
            assertThat(s.getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.USER);
            assertThat(s.getUserCancelIntentId()).isNull();
        }

        @Test
        @DisplayName("意図あり かつ Stripe=予約なし → 24 時間を過ぎた意図は消す（予約はしない）・期限内は待つ")
        void 予約なしは期限で消す() {
            MembershipSubscriptionEntity old = subscription(MembershipSubscriptionStatus.ACTIVE);
            UUID oldIntent = UuidV7.generate(Clock.fixed(now.minus(Duration.ofHours(25)), ZoneOffset.UTC));
            old.recordUserCancelIntent(oldIntent);
            lockedById(old);
            assertThat(service.reconcileIntent(SUB_ID, oldIntent, stripe(false), now, Duration.ofHours(24)))
                    .isEqualTo(ReconcileOutcome.EXPIRED);
            assertThat(old.getUserCancelIntentId()).isNull();
            assertThat(old.getCancelAtPeriodEnd()).isFalse();

            MembershipSubscriptionEntity fresh = subscription(MembershipSubscriptionStatus.ACTIVE);
            UUID freshIntent = UuidV7.generate(Clock.fixed(now.minus(Duration.ofHours(1)), ZoneOffset.UTC));
            fresh.recordUserCancelIntent(freshIntent);
            lockedById(fresh);
            assertThat(service.reconcileIntent(SUB_ID, freshIntent, stripe(false), now, Duration.ofHours(24)))
                    .isEqualTo(ReconcileOutcome.WAITING);
            assertThat(fresh.getUserCancelIntentId()).isEqualTo(freshIntent);
        }

        @Test
        @DisplayName("読んだ後に意図が変わっていたら何もしない")
        void 意図が変わっていたら何もしない() {
            MembershipSubscriptionEntity s = subscription(MembershipSubscriptionStatus.ACTIVE);
            s.recordUserCancelIntent(UuidV7.generate());
            lockedById(s);

            assertThat(service.reconcileIntent(SUB_ID, UuidV7.generate(), stripe(true), now, Duration.ofHours(24)))
                    .isEqualTo(ReconcileOutcome.NOT_APPLICABLE);
            assertThat(s.getCancelAtPeriodEnd()).isFalse();
        }

        @Test
        @DisplayName("検分 major-2/3(c): Stripe=予約中でも払い手退会由来の予約・復旧中なら USER にせず、期限内は待ち・期限後は意図だけ消す")
        void 他由来があれば確定しない() {
            MembershipSubscriptionEntity reserved = subscription(MembershipSubscriptionStatus.ACTIVE);
            reserved.scheduleCancelAtPeriodEnd(MembershipSubscriptionCancelReason.PAYER_WITHDRAWAL);
            UUID fresh = UuidV7.generate(Clock.fixed(now.minus(Duration.ofHours(1)), ZoneOffset.UTC));
            reserved.recordUserCancelIntent(fresh);
            lockedById(reserved);
            assertThat(service.reconcileIntent(SUB_ID, fresh, stripe(true), now, Duration.ofHours(24)))
                    .isEqualTo(ReconcileOutcome.WAITING);
            assertThat(reserved.getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.PAYER_WITHDRAWAL);

            MembershipSubscriptionEntity restoring = subscription(MembershipSubscriptionStatus.ACTIVE);
            UUID old = UuidV7.generate(Clock.fixed(now.minus(Duration.ofHours(25)), ZoneOffset.UTC));
            restoring.recordUserCancelIntent(old);
            lockedById(restoring);
            given(payerWithdrawalTxService.isRestoreInProgress(SUB_ID)).willReturn(true);
            assertThat(service.reconcileIntent(SUB_ID, old, stripe(true), now, Duration.ofHours(24)))
                    .isEqualTo(ReconcileOutcome.EXPIRED);
            assertThat(restoring.getCancelAtPeriodEnd()).isFalse();
            assertThat(restoring.getUserCancelIntentId()).isNull();
            verify(payerWithdrawalTxService, never()).supersedeByUserDecision(any());
        }
    }
}
