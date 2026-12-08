package com.mannschaft.app.payment;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.UuidV7;
import com.mannschaft.app.payment.service.MembershipEligibilityLossRunner.EvaluationContext;
import com.mannschaft.app.payment.service.MembershipUserCancelRunner;
import com.mannschaft.app.payment.service.MembershipUserCancelTxService;
import com.mannschaft.app.payment.service.MembershipUserCancelTxService.IntentSnapshot;
import com.mannschaft.app.payment.service.MembershipUserCancelTxService.ReconcileOutcome;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.stripe.exception.InvalidRequestException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * CMP-261203-2043: {@link MembershipUserCancelRunner}（利用者解約の意図の日次整合）の単体テスト。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("MembershipUserCancelRunner 単体テスト（CMP-261203-2043）")
class MembershipUserCancelRunnerTest {

    @Mock private MembershipUserCancelTxService txService;
    @Mock private StripePaymentProvider stripePaymentProvider;

    private final Instant now = Instant.parse("2026-12-05T18:40:00Z");
    private MembershipUserCancelRunner runner;

    private static final UUID SUB_ID = UUID.fromString("019607a0-0000-7000-8000-0000000000e1");
    private static final String STRIPE_SUB = "sub_ucr";
    private final UUID intent = UuidV7.generate();

    @BeforeEach
    void setUp() {
        runner = new MembershipUserCancelRunner(txService, stripePaymentProvider, Clock.fixed(now, ZoneOffset.UTC));
    }

    private static StripePaymentProvider.SubscriptionDetail detail(String status, boolean cancelAtPeriodEnd) {
        return new StripePaymentProvider.SubscriptionDetail(STRIPE_SUB, status, cancelAtPeriodEnd,
                null, 1_801_440_000L, null, Map.of());
    }

    private EvaluationContext context() {
        return new EvaluationContext(Set.of());
    }

    @Test
    @DisplayName("意図が無ければ Stripe も確定も呼ばない")
    void 意図なしは何もしない() {
        given(txService.findPendingIntent(SUB_ID)).willReturn(Optional.empty());

        assertThat(runner.reconcileIntent(SUB_ID, context())).isEqualTo(ReconcileOutcome.NOT_APPLICABLE);

        verifyNoInteractions(stripePaymentProvider);
        verify(txService, never()).reconcileIntent(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("意図あり → Stripe を読み直して確定区間へ渡す（現在時刻と 24 時間の期限つき）")
    void 読み直して確定区間へ渡す() {
        given(txService.findPendingIntent(SUB_ID))
                .willReturn(Optional.of(new IntentSnapshot(SUB_ID, STRIPE_SUB, intent)));
        StripePaymentProvider.SubscriptionDetail active = detail("active", true);
        given(stripePaymentProvider.retrieveSubscriptionDetail(STRIPE_SUB)).willReturn(active);
        given(txService.reconcileIntent(SUB_ID, intent, active, now, Duration.ofHours(24)))
                .willReturn(ReconcileOutcome.CONFIRMED_USER);

        assertThat(runner.reconcileIntent(SUB_ID, context())).isEqualTo(ReconcileOutcome.CONFIRMED_USER);
        // 読むだけで Stripe へは書かない。
        verify(stripePaymentProvider, never()).cancelSubscriptionAtPeriodEnd(anyString(), anyString());
    }

    @Test
    @DisplayName("Stripe 側が終端（canceled / incomplete_expired）・不在（404）→ WARN だけ・DB に触れない（CMP-261203-2156 の範囲）")
    void 終端は警告だけ() {
        given(txService.findPendingIntent(SUB_ID))
                .willReturn(Optional.of(new IntentSnapshot(SUB_ID, STRIPE_SUB, intent)));
        for (String status : new String[] {"canceled", "incomplete_expired"}) {
            given(stripePaymentProvider.retrieveSubscriptionDetail(STRIPE_SUB)).willReturn(detail(status, false));
            assertThat(runner.reconcileIntent(SUB_ID, context())).isEqualTo(ReconcileOutcome.NOT_APPLICABLE);
        }
        given(stripePaymentProvider.retrieveSubscriptionDetail(STRIPE_SUB)).willThrow(new BusinessException(
                PaymentErrorCode.STRIPE_API_ERROR,
                new InvalidRequestException("No such subscription", null, "req", "resource_missing", 404, null)));
        EvaluationContext context = context();
        assertThat(runner.reconcileIntent(SUB_ID, context)).isEqualTo(ReconcileOutcome.NOT_APPLICABLE);
        assertThat(context.consecutiveStripeFailures()).as("終端・不在は連続失敗に数えない").isZero();

        verify(txService, never()).reconcileIntent(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("Stripe の読み直しの失敗（終端・不在以外）は例外のまま伝え、連続失敗を数える（次回が拾い直す）")
    void 失敗は例外() {
        given(txService.findPendingIntent(SUB_ID))
                .willReturn(Optional.of(new IntentSnapshot(SUB_ID, STRIPE_SUB, intent)));
        given(stripePaymentProvider.retrieveSubscriptionDetail(eq(STRIPE_SUB)))
                .willThrow(new BusinessException(PaymentErrorCode.STRIPE_API_ERROR));
        EvaluationContext context = context();

        assertThatThrownBy(() -> runner.reconcileIntent(SUB_ID, context)).isInstanceOf(BusinessException.class);
        assertThat(context.consecutiveStripeFailures()).isEqualTo(1);
        verify(txService, never()).reconcileIntent(any(), any(), any(), any(), any());
    }
}
