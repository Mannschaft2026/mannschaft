package com.mannschaft.app.payment;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.connect.ConnectAccountRepository;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.entity.MembershipSubscriptionEntity;
import com.mannschaft.app.payment.escrow.ConnectChargeService;
import com.mannschaft.app.payment.repository.MembershipSubscriptionRepository;
import com.mannschaft.app.payment.repository.StripeCustomerRepository;
import com.mannschaft.app.payment.service.MemberPaymentService;
import com.mannschaft.app.payment.service.MembershipSubscriptionService;
import com.mannschaft.app.payment.service.PaymentAuthorizationService;
import com.mannschaft.app.payment.service.PaymentItemService;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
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
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * F08.9 P5 第二波: {@link MembershipSubscriptionService#cancel} の単体テスト。
 *
 * <p>認可（払い手本人/後見/無権原）・cancel_at_period_end 反映・期末日（current_period_end）の応答反映・
 * 状態制約（ACTIVE/PAST_DUE 以外は 409）・404 を検証する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("MembershipSubscriptionService cancel 単体テスト")
class MembershipSubscriptionServiceCancelTest {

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

    @InjectMocks
    private MembershipSubscriptionService service;

    private static final UUID SUB_ID = UUID.fromString("019607a0-0000-7000-8000-0000000000bb");
    private static final Long PAYER = 100L;
    private static final Long BENEFICIARY = 100L;
    private static final Long OTHER = 999L;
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

    @Test
    @DisplayName("正常系: 払い手本人が期末解約予約・cancel_at_period_end=true・期末日を応答に反映")
    void 本人が期末解約() {
        MembershipSubscriptionEntity sub = activeSubscription();
        given(membershipSubscriptionRepository.findByIdAndDeletedAtIsNull(SUB_ID)).willReturn(Optional.of(sub));
        given(stripePaymentProvider.cancelSubscriptionAtPeriodEnd(eq("sub_abc"), anyString()))
                .willReturn(new StripePaymentProvider.SubscriptionInfo("sub_abc", "active", PERIOD_END_EPOCH));
        given(membershipSubscriptionRepository.save(any())).willAnswer(inv -> inv.getArgument(0));

        MembershipSubscriptionEntity result = service.cancel(SUB_ID, PAYER);

        verify(stripePaymentProvider).cancelSubscriptionAtPeriodEnd(eq("sub_abc"), anyString());
        assertThat(result.getCancelAtPeriodEnd()).isTrue();
        assertThat(result.getCurrentPeriodEnd()).isEqualTo(LocalDate.of(2026, 9, 30));
        assertThat(result.getStatus()).isEqualTo(MembershipSubscriptionStatus.ACTIVE);
    }

    @Test
    @DisplayName("正常系: 後見保護者が期末解約（受益者の保護者判定が通れば許可）")
    void 後見が期末解約() {
        MembershipSubscriptionEntity sub = activeSubscription();
        // 払い手は別人だが、操作者(OTHER)は受益者の保護者として権原評価が通る。
        sub = sub.toBuilder().payerUserId(PAYER).beneficiaryUserId(BENEFICIARY).build();
        sub.setId(SUB_ID);
        given(membershipSubscriptionRepository.findByIdAndDeletedAtIsNull(SUB_ID)).willReturn(Optional.of(sub));
        given(paymentAuthorizationService.isGuardian(OTHER, BENEFICIARY)).willReturn(true);
        given(stripePaymentProvider.cancelSubscriptionAtPeriodEnd(eq("sub_abc"), anyString()))
                .willReturn(new StripePaymentProvider.SubscriptionInfo("sub_abc", "active", PERIOD_END_EPOCH));
        given(membershipSubscriptionRepository.save(any())).willAnswer(inv -> inv.getArgument(0));

        MembershipSubscriptionEntity result = service.cancel(SUB_ID, OTHER);

        assertThat(result.getCancelAtPeriodEnd()).isTrue();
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
    }
}
