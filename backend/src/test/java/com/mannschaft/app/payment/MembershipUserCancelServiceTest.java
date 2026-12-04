package com.mannschaft.app.payment;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.connect.ConnectAccountRepository;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.entity.MembershipSubscriptionEntity;
import com.mannschaft.app.payment.escrow.ConnectChargeService;
import com.mannschaft.app.payment.repository.MembershipSubscriptionRepository;
import com.mannschaft.app.payment.repository.StripeCustomerRepository;
import com.mannschaft.app.payment.service.MemberPaymentService;
import com.mannschaft.app.payment.dto.MembershipSubscriptionResponse;
import com.mannschaft.app.payment.service.MembershipSubscriptionService;
import com.mannschaft.app.payment.service.MembershipUserCancelService;
import com.mannschaft.app.payment.service.MembershipUserCancelTxService;
import com.mannschaft.app.payment.service.MembershipUserCancelTxService.CompleteOutcome;
import com.mannschaft.app.payment.service.MembershipUserCancelTxService.PreparedCancel;
import com.mannschaft.app.payment.service.PaymentAuthorizationService;
import com.mannschaft.app.payment.service.PaymentItemService;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * F08.9 P5 第二波: 継続課金の期末解約（{@link MembershipUserCancelService#cancel}。CMP-261203-2043 で
 * {@code MembershipSubscriptionService#cancel} から移設）の単体テスト。権原判定は本物の
 * {@link MembershipSubscriptionService#isPayerOrGuardian}（保護者判定だけモック）を通す。
 *
 * <p>認可（払い手本人/後見/無権原）・状態制約（ACTIVE/PAST_DUE 以外は 409）・404 と、CMP-261203-2043 の
 * 意図先行の 3 段（tx1 で意図を記録 → Stripe（冪等キー {@code sub-cancel-{意図}}）→ tx2 で確定）の順序と、
 * tx2 の結末ごとの応答（確定・別経路で確定済み → 200、振り直し → 5xx、終端化 → 409）を検証する。
 * DB の確定内容（USER・期末日・意図の消去・行ロック）は {@code MembershipUserCancelTxServiceTest} と
 * {@code MembershipUserCancelIntentIT}（実 MySQL）で検証する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("MembershipUserCancelService cancel 単体テスト（旧 MembershipSubscriptionService#cancel）")
class MembershipUserCancelServiceTest {

    @Mock private MembershipSubscriptionRepository membershipSubscriptionRepository;
    @Mock private PaymentItemService paymentItemService;
    @Mock private PaymentAuthorizationService paymentAuthorizationService;
    @Mock private ConnectAccountRepository connectAccountRepository;
    @Mock private ConnectChargeService connectChargeService;
    @Mock private FeePolicyResolver feePolicyResolver;
    @Mock private StripeCustomerRepository stripeCustomerRepository;
    @Mock private StripePaymentProvider stripePaymentProvider;
    @Mock private MemberPaymentService memberPaymentService;
    /**
     * 柱③-B PR-3: 本人が明示的に解約を決めた瞬間、「この期末解約は退会処理由来」という記録を
     * 無効化する協働者（{@code cancel} から呼ばれる）。{@code @InjectMocks} は宣言の無い
     * 引数へ null を渡すため、宣言しないと解約の正常系が NPE で落ちる。
     */
    @Mock private com.mannschaft.app.payment.service.MembershipPayerWithdrawalRunner payerWithdrawalRunner;
    /** CMP-261203-2043: 意図の記録（tx1）と確定（tx2）の DB 区間。 */
    @Mock private MembershipUserCancelTxService userCancelTxService;

    /** 権原判定の正本（isPayerOrGuardian）を持つ本物。保護者判定（paymentAuthorizationService）だけモック。 */
    @InjectMocks
    private MembershipSubscriptionService subscriptionService;

    private MembershipUserCancelService service;

    @BeforeEach
    void setUp() {
        service = new MembershipUserCancelService(membershipSubscriptionRepository, subscriptionService,
                userCancelTxService, stripePaymentProvider);
    }

    private static final UUID SUB_ID = UUID.fromString("019607a0-0000-7000-8000-0000000000bb");
    private static final Long PAYER = 100L;
    private static final Long BENEFICIARY = 100L;
    private static final Long OTHER = 999L;
    private static final UUID INTENT = UUID.fromString("019607a0-0000-7000-8000-0000000000cc");
    private static final long PERIOD_END_EPOCH = LocalDate.of(2026, 9, 30)
            .atStartOfDay(ZoneId.systemDefault()).toEpochSecond();

    private MembershipSubscriptionEntity activeSubscription() {
        MembershipSubscriptionEntity sub = MembershipSubscriptionEntity.builder()
                .paymentItemId(1L)
                .beneficiaryUserId(BENEFICIARY)
                .payerUserId(PAYER)
                .scopeKind(ScopeKind.TEAM).scopeId(50L)
                .payeeConnectAccountId(UUID.randomUUID())
                .billingInterval(BillingInterval.MONTHLY)
                .status(MembershipSubscriptionStatus.ACTIVE)
                .feePolicyKey("DEFAULT")
                .faceAmount(3000).currency("JPY")
                .stripeSubscriptionId("sub_abc")
                .cancelAtPeriodEnd(false)
                .build();
        sub.setId(SUB_ID);
        return sub;
    }

    /** tx2 の確定後に読み直す行（USER で予約済み・期末日反映済み）。 */
    private MembershipSubscriptionEntity confirmed(MembershipSubscriptionEntity base) {
        base.scheduleCancelAtPeriodEnd(MembershipSubscriptionCancelReason.USER);
        base.applyCurrentPeriod(null, LocalDate.of(2026, 9, 30));
        return base;
    }

    private void givenPrepared() {
        given(userCancelTxService.prepare(SUB_ID, PAYER, BENEFICIARY))
                .willReturn(new PreparedCancel(SUB_ID, "sub_abc", INTENT));
        given(stripePaymentProvider.cancelSubscriptionAtPeriodEnd(eq("sub_abc"), anyString()))
                .willReturn(new StripePaymentProvider.SubscriptionInfo("sub_abc", "active", PERIOD_END_EPOCH));
    }

    @Test
    @DisplayName("正常系: 払い手本人が期末解約予約 — tx1（意図）→ Stripe（sub-cancel-{意図}）→ tx2（確定）の順で、確定後の行を返す（CMP-261203-2043）")
    void 本人が期末解約() {
        MembershipSubscriptionEntity sub = activeSubscription();
        given(membershipSubscriptionRepository.findByIdAndDeletedAtIsNull(SUB_ID))
                .willReturn(Optional.of(sub), Optional.of(confirmed(activeSubscription())));
        givenPrepared();
        given(userCancelTxService.complete(SUB_ID, INTENT, PERIOD_END_EPOCH)).willReturn(CompleteOutcome.CONFIRMED);

        MembershipSubscriptionResponse result = service.cancel(SUB_ID, PAYER);

        InOrder order = inOrder(userCancelTxService, stripePaymentProvider);
        order.verify(userCancelTxService).prepare(SUB_ID, PAYER, BENEFICIARY);
        order.verify(stripePaymentProvider).cancelSubscriptionAtPeriodEnd("sub_abc", "sub-cancel-" + INTENT);
        order.verify(userCancelTxService).complete(SUB_ID, INTENT, PERIOD_END_EPOCH);
        assertThat(result.getCancelAtPeriodEnd()).isTrue();
        assertThat(result.getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.USER);
        assertThat(result.getCurrentPeriodEnd()).isEqualTo(LocalDate.of(2026, 9, 30));
        assertThat(result.getStatus()).isEqualTo(MembershipSubscriptionStatus.ACTIVE.name());
        // 本サービスは DB を直接書かない（書き込みは tx1/tx2 だけ）。
        verify(membershipSubscriptionRepository, never()).save(any());
    }

    @Test
    @DisplayName("正常系: 後見保護者が期末解約（受益者の保護者判定が通れば許可）")
    void 後見が期末解約() {
        MembershipSubscriptionEntity sub = activeSubscription();
        // 払い手は別人だが、操作者(OTHER)は受益者の保護者として権原評価が通る。
        sub = sub.toBuilder().payerUserId(PAYER).beneficiaryUserId(BENEFICIARY).build();
        sub.setId(SUB_ID);
        given(membershipSubscriptionRepository.findByIdAndDeletedAtIsNull(SUB_ID))
                .willReturn(Optional.of(sub), Optional.of(confirmed(activeSubscription())));
        given(paymentAuthorizationService.isGuardian(OTHER, BENEFICIARY)).willReturn(true);
        givenPrepared();
        given(userCancelTxService.complete(SUB_ID, INTENT, PERIOD_END_EPOCH)).willReturn(CompleteOutcome.CONFIRMED);

        MembershipSubscriptionResponse result = service.cancel(SUB_ID, OTHER);

        assertThat(result.getCancelAtPeriodEnd()).isTrue();
    }

    @Test
    @DisplayName("CMP-261203-2043 AC4: tx1 と tx2 の間に updated webhook が先に確定していても 200（ALREADY_CONFIRMED）")
    void 別経路で確定済みでも200() {
        given(membershipSubscriptionRepository.findByIdAndDeletedAtIsNull(SUB_ID))
                .willReturn(Optional.of(activeSubscription()), Optional.of(confirmed(activeSubscription())));
        givenPrepared();
        given(userCancelTxService.complete(SUB_ID, INTENT, PERIOD_END_EPOCH))
                .willReturn(CompleteOutcome.ALREADY_CONFIRMED);

        MembershipSubscriptionResponse result = service.cancel(SUB_ID, PAYER);

        assertThat(result.getCancelAtPeriodEnd()).isTrue();
    }

    @Test
    @DisplayName("CMP-261203-2043 AC1: Stripe は成功・tx2 が失敗 → 例外をそのまま伝える（5xx。意図は tx1 で確定済みのまま残る）")
    void tx2失敗は5xx() {
        given(membershipSubscriptionRepository.findByIdAndDeletedAtIsNull(SUB_ID))
                .willReturn(Optional.of(activeSubscription()));
        givenPrepared();
        given(userCancelTxService.complete(SUB_ID, INTENT, PERIOD_END_EPOCH))
                .willThrow(new org.springframework.dao.CannotAcquireLockException("tx2 失敗"));

        assertThatThrownBy(() -> service.cancel(SUB_ID, PAYER))
                .isInstanceOf(org.springframework.dao.CannotAcquireLockException.class);

        verify(stripePaymentProvider).cancelSubscriptionAtPeriodEnd("sub_abc", "sub-cancel-" + INTENT);
    }

    @Test
    @DisplayName("CMP-261203-2043: 意図が振り直されていた（SUPERSEDED）→ COMMON_999（5xx）。確定しない")
    void 振り直しは5xx() {
        given(membershipSubscriptionRepository.findByIdAndDeletedAtIsNull(SUB_ID))
                .willReturn(Optional.of(activeSubscription()));
        givenPrepared();
        given(userCancelTxService.complete(SUB_ID, INTENT, PERIOD_END_EPOCH)).willReturn(CompleteOutcome.SUPERSEDED);

        assertThatThrownBy(() -> service.cancel(SUB_ID, PAYER))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(com.mannschaft.app.common.CommonErrorCode.COMMON_999);
    }

    @Test
    @DisplayName("CMP-261203-2043 AC10: tx2 の時点で終端化していた（NOT_ACTIVE）→ 409 SUBSCRIPTION_NOT_ACTIVE")
    void 確定時に終端化していたら409() {
        given(membershipSubscriptionRepository.findByIdAndDeletedAtIsNull(SUB_ID))
                .willReturn(Optional.of(activeSubscription()));
        givenPrepared();
        given(userCancelTxService.complete(SUB_ID, INTENT, PERIOD_END_EPOCH)).willReturn(CompleteOutcome.NOT_ACTIVE);

        assertThatThrownBy(() -> service.cancel(SUB_ID, PAYER))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(MembershipBillingErrorCode.SUBSCRIPTION_NOT_ACTIVE);
    }

    @Test
    @DisplayName("CMP-261203-2043: Stripe が失敗したら tx2 を呼ばない（意図は残り、再試行は同じキーで収束する）")
    void Stripe失敗ならtx2を呼ばない() {
        given(membershipSubscriptionRepository.findByIdAndDeletedAtIsNull(SUB_ID))
                .willReturn(Optional.of(activeSubscription()));
        given(userCancelTxService.prepare(SUB_ID, PAYER, BENEFICIARY))
                .willReturn(new PreparedCancel(SUB_ID, "sub_abc", INTENT));
        given(stripePaymentProvider.cancelSubscriptionAtPeriodEnd(eq("sub_abc"), anyString()))
                .willThrow(new BusinessException(PaymentErrorCode.STRIPE_API_ERROR));

        assertThatThrownBy(() -> service.cancel(SUB_ID, PAYER)).isInstanceOf(BusinessException.class);

        verify(userCancelTxService, never()).complete(any(), any(), any());
        verify(userCancelTxService, never()).abandonIntent(any(), any());
    }

    @Test
    @DisplayName("検分 major-3(b): Stripe が確定的なエラー（4xx）を返したら意図を消し、例外は握り潰さない。409・429・5xx は意図を残す")
    void Stripeの確定的エラーは意図を消す() {
        given(membershipSubscriptionRepository.findByIdAndDeletedAtIsNull(SUB_ID))
                .willReturn(Optional.of(activeSubscription()));
        given(userCancelTxService.prepare(SUB_ID, PAYER, BENEFICIARY))
                .willReturn(new PreparedCancel(SUB_ID, "sub_abc", INTENT));
        given(userCancelTxService.abandonIntent(SUB_ID, INTENT)).willReturn(true);
        given(stripePaymentProvider.cancelSubscriptionAtPeriodEnd(eq("sub_abc"), anyString()))
                .willThrow(new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, stripeError(400)));

        assertThatThrownBy(() -> service.cancel(SUB_ID, PAYER)).isInstanceOf(BusinessException.class);

        verify(userCancelTxService).abandonIntent(SUB_ID, INTENT);
        verify(userCancelTxService, never()).complete(any(), any(), any());

        for (int transientStatus : new int[] {409, 429, 500}) {
            org.mockito.Mockito.clearInvocations(userCancelTxService);
            given(stripePaymentProvider.cancelSubscriptionAtPeriodEnd(eq("sub_abc"), anyString()))
                    .willThrow(new BusinessException(PaymentErrorCode.STRIPE_API_ERROR, stripeError(transientStatus)));
            assertThatThrownBy(() -> service.cancel(SUB_ID, PAYER)).isInstanceOf(BusinessException.class);
            verify(userCancelTxService, never()).abandonIntent(any(), any());
        }
    }

    private static com.stripe.exception.InvalidRequestException stripeError(int status) {
        return new com.stripe.exception.InvalidRequestException("stripe error", null, "req", "invalid", status, null);
    }

    @Test
    @DisplayName("CMP-261203-2043: tx1 が 404（権原評価の後に払い手が変わった等）なら Stripe を呼ばない")
    void tx1が404ならStripeを呼ばない() {
        given(membershipSubscriptionRepository.findByIdAndDeletedAtIsNull(SUB_ID))
                .willReturn(Optional.of(activeSubscription()));
        given(userCancelTxService.prepare(SUB_ID, PAYER, BENEFICIARY))
                .willThrow(new BusinessException(MembershipBillingErrorCode.SUBSCRIPTION_NOT_FOUND));

        assertThatThrownBy(() -> service.cancel(SUB_ID, PAYER))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(MembershipBillingErrorCode.SUBSCRIPTION_NOT_FOUND);
        verify(stripePaymentProvider, never()).cancelSubscriptionAtPeriodEnd(anyString(), anyString());
    }

    @Test
    @DisplayName("異常系: 所有者でも後見でもない操作者は不在と同じ 404 SUBSCRIPTION_NOT_FOUND・Stripe 呼ばない（CMP-261203-2306）")
    void 無権原は不在と同じ404() {
        MembershipSubscriptionEntity sub = activeSubscription();
        given(membershipSubscriptionRepository.findByIdAndDeletedAtIsNull(SUB_ID)).willReturn(Optional.of(sub));
        given(paymentAuthorizationService.isGuardian(OTHER, BENEFICIARY)).willReturn(false);

        assertThatThrownBy(() -> service.cancel(SUB_ID, OTHER))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(MembershipBillingErrorCode.SUBSCRIPTION_NOT_FOUND);

        verify(stripePaymentProvider, never()).cancelSubscriptionAtPeriodEnd(anyString(), anyString());
        verify(userCancelTxService, never()).prepare(any(), any(), any());
    }

    @Test
    @DisplayName("異常系: 保護者が払う契約の受益者本人は解約できない — 404 SUBSCRIPTION_NOT_FOUND・保護者判定も Stripe も呼ばない（CMP-261203-2305）")
    void 払い手でない受益者本人は解約できない() {
        Long parent = 200L;
        MembershipSubscriptionEntity sub = activeSubscription().toBuilder().payerUserId(parent).build();
        sub.setId(SUB_ID);
        given(membershipSubscriptionRepository.findByIdAndDeletedAtIsNull(SUB_ID)).willReturn(Optional.of(sub));

        assertThatThrownBy(() -> service.cancel(SUB_ID, BENEFICIARY))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(MembershipBillingErrorCode.SUBSCRIPTION_NOT_FOUND);

        verify(paymentAuthorizationService, never()).isGuardian(any(), any());
        verify(paymentAuthorizationService, never()).authorizePayment(any(), any(), any(), org.mockito.ArgumentMatchers.anyBoolean());
        verify(stripePaymentProvider, never()).cancelSubscriptionAtPeriodEnd(anyString(), anyString());
        verify(userCancelTxService, never()).prepare(any(), any(), any());
    }

    @Test
    @DisplayName("異常系: 存在しないサブスクは 404")
    void 不在は404() {
        given(membershipSubscriptionRepository.findByIdAndDeletedAtIsNull(SUB_ID)).willReturn(Optional.empty());

        assertThatThrownBy(() -> service.cancel(SUB_ID, PAYER))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(MembershipBillingErrorCode.SUBSCRIPTION_NOT_FOUND);
    }

    @Test
    @DisplayName("異常系: PENDING は ACTIVE/PAST_DUE でないため 409・Stripe 呼ばない")
    void PENDINGは409() {
        MembershipSubscriptionEntity sub = activeSubscription().toBuilder()
                .status(MembershipSubscriptionStatus.PENDING).build();
        sub.setId(SUB_ID);
        given(membershipSubscriptionRepository.findByIdAndDeletedAtIsNull(SUB_ID)).willReturn(Optional.of(sub));

        assertThatThrownBy(() -> service.cancel(SUB_ID, PAYER))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(MembershipBillingErrorCode.SUBSCRIPTION_NOT_ACTIVE);

        verify(stripePaymentProvider, never()).cancelSubscriptionAtPeriodEnd(anyString(), anyString());
        verify(userCancelTxService, never()).prepare(any(), any(), any());
    }
}
